// SPDX-License-Identifier: GPL-3.0-only
use std::{
    collections::{BTreeMap, HashMap, VecDeque},
    net::{Ipv4Addr, SocketAddr},
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use axum::Json;
use axum::Router;
use axum::body::{Body, Bytes};
use axum::extract::{Path as RoutePath, Query, Request, State};
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode, header};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use hongguo_playback::resume_target;
use hongguo_playback::social::{
    Danmaku, DanmakuCursor, DiscoveryCursor, DiscoveryGroup, Reservation, Social,
    valid_discovery_filters,
};
use hongguo_playback::source::{
    AuthorizedSources, PlaybackScope, RemoteMp4, SelectedSource, authorized_media_client,
};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncReadExt;
use tokio::net::TcpListener;
use tokio::sync::{Mutex, Semaphore};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::account::{Account, AccountStatus};
use crate::backup;
use crate::catalog::{Category, Detail, PreviewUnavailable, RankBoard, Series, Site, valid_id};
use crate::library::{LibraryStore, Preferences, WatchPosition};
use crate::media;
use crate::updates;

#[path = "cloud_library.rs"]
mod cloud_library;
#[path = "health.rs"]
mod health;

const MAX_SESSIONS: usize = 4;

type ApiResult<T> = Result<T, ApiError>;

struct ApiError(StatusCode, String);

impl ApiError {
    fn bad_request(message: impl Into<String>) -> Self {
        Self(StatusCode::BAD_REQUEST, message.into())
    }

    fn gone() -> Self {
        Self(
            StatusCode::GONE,
            "播放会话已关闭，请重新打开该集".to_owned(),
        )
    }

    fn upstream(error: anyhow::Error) -> Self {
        let status = if error.is::<PreviewUnavailable>() {
            StatusCode::NOT_FOUND
        } else {
            StatusCode::BAD_GATEWAY
        };
        Self(status, error.to_string())
    }

    fn storage(error: anyhow::Error) -> Self {
        Self(StatusCode::INTERNAL_SERVER_ERROR, error.to_string())
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (self.0, Json(serde_json::json!({ "error": self.1 }))).into_response()
    }
}

struct Session {
    token: Uuid,
    series: Series,
    episode: String,
    number: usize,
    episode_count: usize,
    account_revision: Uuid,
    last_cloud_upload: Option<Instant>,
    danmaku_cursors: VecDeque<(Uuid, DanmakuCursor)>,
    media: Arc<RemoteMp4>,
    source: SelectedSource,
    compatible_source: Option<SelectedSource>,
    scope: PlaybackScope,
    cancel: CancellationToken,
    last_sequence: u64,
    last_used: Instant,
}

impl Drop for Session {
    fn drop(&mut self) {
        self.cancel.cancel();
    }
}

#[derive(Clone)]
struct App {
    health: Arc<health::Health>,
    provider: Option<Arc<hongguo_playback::provider::ProviderStore>>,
    registered: Arc<hongguo_playback::registered::RegisteredSource>,
    site: Site,
    social: Arc<Social>,
    discovery_cursors: Arc<Mutex<VecDeque<DiscoveryContinuation>>>,
    cloud: Arc<cloud_library::CloudLibrary>,
    reservation_writes: Arc<Mutex<(Uuid, HashMap<String, ReservationStatus>)>>,
    account: Arc<Account>,
    store: Arc<LibraryStore>,
    sources: Arc<AuthorizedSources>,
    full_media: reqwest::Client,
    sessions: Arc<Mutex<VecDeque<Session>>>,
    readers: Arc<Semaphore>,
    prepares: Arc<Semaphore>,
    update_download: Arc<Semaphore>,
}

impl App {
    async fn account_site(&self) -> Site {
        self.site.with_cookie(self.account.authorization().await.1)
    }

    async fn detail(&self, site: &Site, id: &str) -> Result<Detail> {
        site.full_detail(id, &self.social).await
    }
}

/// The monitor keeps one private URL across restarts and has no player/account routes.
pub struct MonitorConfig {
    bind: SocketAddr,
    origin: Option<String>,
    public_origin: Option<String>,
}

impl MonitorConfig {
    pub fn from_env() -> Result<Self> {
        let bind = std::env::var("HONGGUO_MONITOR_BIND")
            .unwrap_or_else(|_| "127.0.0.1:9173".into())
            .parse()
            .context("HONGGUO_MONITOR_BIND 须为 IP:端口")?;
        Self::new(bind, std::env::var("HONGGUO_MONITOR_ORIGIN").ok())?.with_public_origin(
            std::env::var("HONGGUO_MONITOR_PUBLIC_ORIGIN")
                .ok()
                .filter(|origin| !origin.trim().is_empty()),
        )
    }

    pub fn new(bind: SocketAddr, origin: Option<String>) -> Result<Self> {
        anyhow::ensure!(bind.port() != 0, "监测服务需要固定端口");
        anyhow::ensure!(
            bind.ip().is_loopback() || origin.is_some(),
            "局域网监听需要设置 HONGGUO_MONITOR_ORIGIN 为页面的完整来源地址"
        );
        let origin = origin
            .map(|origin| -> Result<String> {
                let url = reqwest::Url::parse(&origin).context("监测页面来源地址无效")?;
                anyhow::ensure!(
                    matches!(url.scheme(), "http" | "https")
                        && url.host_str().is_some_and(|host| !host.contains('*')
                            && host != "0.0.0.0"
                            && host != "[::]")
                        && url.username().is_empty()
                        && url.password().is_none()
                        && url.path() == "/"
                        && url.query().is_none()
                        && url.fragment().is_none(),
                    "监测页面来源须为明确的 HTTP(S) 地址，不包含路径、账户或通配符"
                );
                Ok(url.origin().ascii_serialization())
            })
            .transpose()?;
        Ok(Self {
            bind,
            origin,
            public_origin: None,
        })
    }
    pub fn with_public_origin(mut self, origin: Option<String>) -> Result<Self> {
        self.public_origin = origin
            .filter(|s| !s.trim().is_empty())
            .map(|origin| -> Result<String> {
                let url = reqwest::Url::parse(origin.trim()).context("公开状态页来源地址无效")?;
                anyhow::ensure!(
                    url.scheme() == "https"
                        && url
                            .host_str()
                            .is_some_and(|h| !h.contains('*') && h != "0.0.0.0" && h != "[::]")
                        && url.username().is_empty()
                        && url.password().is_none()
                        && url.path() == "/"
                        && url.query().is_none()
                        && url.fragment().is_none(),
                    "公开状态页来源须为明确的 HTTPS 地址，不包含路径、账户或通配符"
                );
                let normalized = url.origin().ascii_serialization();
                let private_authority = self
                    .origin
                    .as_deref()
                    .and_then(|private| private.split_once("://").map(|(_, host)| host.to_owned()))
                    .unwrap_or_else(|| self.bind.to_string());
                anyhow::ensure!(
                    normalized.split_once("://").map(|(_, host)| host)
                        != Some(private_authority.as_str()),
                    "公开状态页须使用不同于管理端的主机来源"
                );
                Ok(normalized)
            })
            .transpose()?;
        Ok(self)
    }
}

fn monitor_token(data_dir: &Path) -> Result<String> {
    use std::io::Write;
    std::fs::create_dir_all(data_dir)?;
    let path = data_dir.join("monitor-token");
    if !path.exists() {
        let token = Uuid::new_v4().simple().to_string();
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        match options.open(&path) {
            Ok(mut file) => {
                file.write_all(token.as_bytes())?;
                file.sync_all()?;
            }
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(error) => return Err(error.into()),
        }
    }
    let token = std::fs::read_to_string(&path).context("无法读取监测页面访问标识")?;
    anyhow::ensure!(
        token.len() == 32 && token.bytes().all(|c| c.is_ascii_hexdigit()),
        "监测页面访问标识损坏，请恢复 monitor-token 文件"
    );
    Ok(token)
}

pub struct RunningServer {
    pub url: String,
    task: JoinHandle<()>,
    stop: CancellationToken,
    health: Arc<health::Health>,
}

impl RunningServer {
    pub async fn shutdown(mut self) {
        self.stop.cancel();
        self.health.shutdown().await;
        let _ = tokio::time::timeout(Duration::from_secs(5), &mut self.task).await;
    }
}

impl Drop for RunningServer {
    fn drop(&mut self) {
        self.stop.cancel();
        self.task.abort();
    }
}

pub async fn start(data_dir: &Path) -> Result<RunningServer> {
    start_service(data_dir, None).await
}

pub async fn start_monitor(data_dir: &Path, config: MonitorConfig) -> Result<RunningServer> {
    start_service(data_dir, Some(config)).await
}

async fn start_service(data_dir: &Path, monitor: Option<MonitorConfig>) -> Result<RunningServer> {
    let bind = monitor
        .as_ref()
        .map(|config| config.bind)
        .unwrap_or_else(|| (Ipv4Addr::LOCALHOST, 0).into());
    let listener = TcpListener::bind(bind)
        .await
        .context("无法启动本地服务，请检查监听地址和端口")?;
    let origin = monitor
        .as_ref()
        .and_then(|config| config.origin.clone())
        .unwrap_or_else(|| format!("http://{}", listener.local_addr().expect("bound listener")));
    let authority = origin
        .split_once("://")
        .expect("validated HTTP origin")
        .1
        .to_owned();
    let token = if monitor.is_some() {
        monitor_token(data_dir)?
    } else {
        Uuid::new_v4().simple().to_string()
    };
    let route = format!("/{token}");
    let scope = format!("{origin}{route}/");
    let url = format!(
        "{scope}{}",
        if monitor.is_some() {
            "health.html"
        } else {
            "index.html"
        }
    );
    let sources = std::env::var_os("HONGGUO_PLAYBACK_MANIFEST")
        .map(|path| AuthorizedSources::load(Path::new(&path)))
        .transpose()?
        .unwrap_or_default();
    let store = Arc::new(LibraryStore::open(data_dir)?);
    let registered = hongguo_playback::registered::RegisteredSource::new()?;
    #[cfg(any(target_os = "macos", target_os = "windows"))]
    let registered =
        registered.with_profile_store(crate::vault::AnonymousProfileVault::new(data_dir));
    let provider =
        hongguo_playback::provider::ProviderStore::configured(&data_dir.join("playback-provider"))?
            .map(Arc::new);
    let registered = if let Some(provider) = &provider {
        let updater = provider.clone();
        let route = store.preferences()?.update_route;
        if monitor.is_none() {
            tokio::spawn(async move {
                let _ = updates::stage_provider(updater, route).await;
            });
        }
        registered.with_provider_store(provider.clone())
    } else {
        registered
    };
    let registered = Arc::new(registered);
    let site = Site::new().context("无法初始化官网连接")?;
    let social = Arc::new(Social::new(registered.clone())?);
    let health = health::Health::open(
        data_dir,
        site.clone(),
        social.clone(),
        registered.clone(),
        authorized_media_client()?,
        provider.clone(),
    );
    health.scheduler();
    let service_health = health.clone();
    let app = App {
        health,
        provider,
        social,
        discovery_cursors: Arc::default(),
        cloud: Arc::default(),
        registered,
        reservation_writes: Arc::new(Mutex::new((Uuid::nil(), HashMap::new()))),
        site,
        store,
        account: Arc::new(Account::new(data_dir)?),
        sources: Arc::new(sources),
        full_media: authorized_media_client()?,
        sessions: Arc::new(Mutex::new(VecDeque::new())),
        readers: Arc::new(Semaphore::new(6)),
        prepares: Arc::new(Semaphore::new(4)),
        update_download: Arc::new(Semaphore::new(1)),
    };
    if monitor.is_none() {
        let account = app.account.clone();
        tokio::spawn(async move { account.restore().await });
    }
    let routes = Router::new()
        .route(
            "/index.html",
            get(|| async {
                asset(
                    "text/html; charset=utf-8",
                    include_bytes!("../ui/index.html"),
                )
            }),
        )
        .route(
            "/danmaku.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/danmaku.js"),
                )
            }),
        )
        .route(
            "/app.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/app.js"),
                )
            }),
        )
        .route(
            "/settings.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/settings.js"),
                )
            }),
        )
        .route(
            "/style.css",
            get(|| async { asset("text/css; charset=utf-8", include_bytes!("../ui/style.css")) }),
        )
        .route(
            "/brand.png",
            get(|| async {
                asset(
                    "image/png",
                    include_bytes!(
                        "../../kotlin-tv/app/src/main/res/drawable-nodpi/brand_mark.png"
                    ),
                )
            }),
        )
        .route("/api/catalog", get(catalog))
        .route(
            "/discovery.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/discovery.js"),
                )
            }),
        )
        .route("/api/discovery", post(discovery))
        .route("/api/search/suggestions", get(search_suggestions))
        .route(
            "/api/search/recent",
            get(recent_searches)
                .post(remember_search)
                .delete(clear_recent_searches),
        )
        .route("/api/rank", get(rank))
        .route("/api/preferences", get(preferences).post(save_preferences))
        .route(
            "/api/app",
            get(|| async {
                Json(serde_json::json!({
                    "version": env!("CARGO_PKG_VERSION"),
                    "project": updates::PROJECT,
                }))
            }),
        )
        .route("/api/provider", get(provider_status).post(update_provider))
        .route("/api/update", get(check_update))
        .route(
            "/api/update/download",
            get(download_update).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route("/api/account", get(account_status).delete(account_logout))
        .route(
            "/api/account/qr",
            post(account_start).delete(account_cancel),
        )
        .route("/api/account/qr/{id}", get(account_qr).post(account_poll))
        .route("/api/detail/{id}", get(detail))
        .route("/api/detail/{id}/related", get(related_works))
        .route("/api/reservations", get(reservations).post(reserve))
        .route(
            "/api/detail/{id}/episodes/{episode}/comments",
            get(episode_comments),
        )
        .route("/api/library", get(library))
        .route("/api/cloud-history", get(cloud_library::cloud_history))
        .route(
            "/api/cloud-favorite",
            get(cloud_library::cloud_favorites).post(cloud_library::cloud_favorite),
        )
        .route(
            "/api/library/backup",
            get(export_backup).post(import_backup),
        )
        .route("/api/favorite", post(favorite))
        .route("/api/later", post(later))
        .route("/api/play", post(play))
        .route("/api/play/{token}", delete(stop))
        .route("/api/play/{token}/progress", post(progress))
        .route("/api/play/{token}/recover", post(recover))
        .route("/api/play/{token}/next-season", get(next_season))
        .route("/api/play/{token}/danmaku", get(danmaku))
        .route("/media/{token}", get(video))
        .merge(health_routes());
    let routes = if monitor.is_some() {
        health_routes().route("/api/app", get(|| async {
            Json(serde_json::json!({"version": env!("CARGO_PKG_VERSION"), "project": updates::PROJECT, "monitor": true}))
        }))
    } else {
        routes
    };
    let public_enabled = monitor.is_some();
    let public_origin = monitor
        .as_ref()
        .and_then(|config| config.public_origin.clone());
    let public_routes = public_enabled.then(|| public_status_routes().with_state(app.clone()));
    let routes = routes.with_state(app);
    let mut router = Router::new().nest(&route, routes);
    if let Some(public) = public_routes {
        router = router.merge(public);
    }
    let router = router.layer(middleware::from_fn(move |request: Request, next: Next| {
        let authority = authority.clone();
        let origin = origin.clone();
        let public_origin = public_origin.clone();
        async move {
            if public_enabled
                && (request.uri().path() == "/status"
                    || request.uri().path().starts_with("/status/"))
            {
                public_status_guard(request, next, &authority, &origin, public_origin.as_deref())
                    .await
            } else {
                guard(request, next, &authority, &origin).await
            }
        }
    }));
    let stop = CancellationToken::new();
    let signal = stop.clone();
    let task = tokio::spawn(async move {
        if axum::serve(listener, router)
            .with_graceful_shutdown(signal.cancelled_owned())
            .await
            .is_err()
        {
            eprintln!("本地服务已停止");
        }
    });
    Ok(RunningServer {
        url,
        task,
        stop,
        health: service_health,
    })
}

fn health_routes() -> Router<App> {
    Router::new()
        .route(
            "/health.html",
            get(|| async {
                asset(
                    "text/html; charset=utf-8",
                    include_bytes!("../ui/health.html"),
                )
            }),
        )
        .route(
            "/health.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/health.js"),
                )
            }),
        )
        .route(
            "/health.css",
            get(|| async {
                asset(
                    "text/css; charset=utf-8",
                    include_bytes!("../ui/health.css"),
                )
            }),
        )
        .route("/api/health", get(health::snapshot))
        .route("/api/health/settings", post(health::settings))
        .route(
            "/api/health/runs",
            post(health::start).delete(health::cancel),
        )
        .route("/api/health/webhook/test", post(health::webhook_test))
        .route("/api/health/webhook/retry", post(health::webhook_retry))
        .route(
            "/logo.png",
            get(|| async {
                asset(
                    "image/png",
                    include_bytes!("../../assets/brand/logo-pixel.png"),
                )
            }),
        )
}

fn public_status_routes() -> Router<App> {
    Router::new()
        .route(
            "/status",
            get(|| async { axum::response::Redirect::permanent("/status/") }),
        )
        .route(
            "/status/",
            get(|| async {
                asset(
                    "text/html; charset=utf-8",
                    include_bytes!("../ui/status.html"),
                )
            }),
        )
        .route(
            "/status/status.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_bytes!("../ui/status.js"),
                )
            }),
        )
        .route(
            "/status/status.css",
            get(|| async {
                asset(
                    "text/css; charset=utf-8",
                    include_bytes!("../ui/status.css"),
                )
            }),
        )
        .route(
            "/status/logo.png",
            get(|| async {
                asset(
                    "image/png",
                    include_bytes!("../../assets/brand/logo-pixel.png"),
                )
            }),
        )
        .route("/status/api/health", get(health::public_snapshot))
}
async fn public_status_guard(
    request: Request,
    next: Next,
    authority: &str,
    origin: &str,
    public_origin: Option<&str>,
) -> Response {
    let host = request
        .headers()
        .get(header::HOST)
        .and_then(|h| h.to_str().ok());
    let public_authority =
        public_origin.and_then(|value| value.split_once("://").map(|(_, authority)| authority));
    let origin_header = request.headers().get(header::ORIGIN);
    if (host != Some(authority) && (public_authority.is_none() || host != public_authority))
        || origin_header.is_some_and(|value| {
            value.as_bytes() != origin.as_bytes()
                && public_origin.is_none_or(|public| value.as_bytes() != public.as_bytes())
        })
    {
        return protected_response(StatusCode::FORBIDDEN.into_response());
    }
    if !matches!(*request.method(), Method::GET | Method::HEAD) {
        return protected_response(
            (
                StatusCode::METHOD_NOT_ALLOWED,
                [(header::ALLOW, "GET, HEAD")],
            )
                .into_response(),
        );
    }
    protected_response(next.run(request).await)
}

async fn guard(request: Request, next: Next, authority: &str, origin: &str) -> Response {
    let headers = request.headers();
    if headers
        .get(header::HOST)
        .and_then(|value| value.to_str().ok())
        != Some(authority)
        || headers
            .get(header::ORIGIN)
            .is_some_and(|value| value.as_bytes() != origin.as_bytes())
    {
        return StatusCode::FORBIDDEN.into_response();
    }
    protected_response(next.run(request).await)
}
fn protected_response(mut response: Response) -> Response {
    let headers = response.headers_mut();
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    headers.insert(header::CONTENT_SECURITY_POLICY, HeaderValue::from_static(
        "default-src 'self'; img-src 'self' https:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"
    ));
    response
}

fn asset(content_type: &'static str, bytes: &'static [u8]) -> Response {
    ([(header::CONTENT_TYPE, content_type)], Body::from(bytes)).into_response()
}

#[derive(Deserialize)]
struct DiscoveryQuery {
    filters: BTreeMap<String, String>,
    cursor: Option<Uuid>,
}

struct DiscoveryContinuation {
    id: Uuid,
    issued: Instant,
    cursor: DiscoveryCursor,
}

#[derive(Serialize)]
struct DiscoveryResponse {
    items: Vec<Series>,
    groups: Vec<DiscoveryGroup>,
    next: Option<Uuid>,
}

async fn discovery(
    State(app): State<App>,
    Json(query): Json<DiscoveryQuery>,
) -> ApiResult<Json<DiscoveryResponse>> {
    if !valid_discovery_filters(&query.filters) {
        return Err(ApiError::bad_request("筛选条件无效"));
    }
    let continuation = if let Some(id) = query.cursor {
        let mut rows = app.discovery_cursors.lock().await;
        rows.retain(|row| row.issued.elapsed() < Duration::from_secs(1800));
        let row = rows
            .iter()
            .find(|row| row.id == id && row.cursor.matches_filters(&query.filters))
            .ok_or_else(|| ApiError::bad_request("筛选续页已失效，请刷新结果"))?;
        Some(row.cursor.clone())
    } else {
        None
    };
    let page = app
        .social
        .discover(&query.filters, continuation.as_ref())
        .await
        .map_err(ApiError::upstream)?;
    let next = if let Some(cursor) = page.next {
        let mut rows = app.discovery_cursors.lock().await;
        let id = Uuid::new_v4();
        if rows.len() >= 256 {
            rows.pop_front();
        }
        rows.push_back(DiscoveryContinuation {
            id,
            issued: Instant::now(),
            cursor,
        });
        Some(id)
    } else {
        None
    };
    Ok(Json(DiscoveryResponse {
        items: page.items,
        groups: page.groups,
        next,
    }))
}

#[derive(Deserialize)]
struct CatalogQuery {
    category: Option<Category>,
    topic: Option<String>,
    q: Option<String>,
    page: Option<u32>,
}

async fn catalog(
    State(app): State<App>,
    Query(query): Query<CatalogQuery>,
) -> ApiResult<impl IntoResponse> {
    let page = query.page.unwrap_or(1);
    if !(1..=100).contains(&page) {
        return Err(ApiError::bad_request("页码无效"));
    }
    let keyword = query.q.as_deref().unwrap_or_default().trim();
    if keyword.chars().count() > 80 {
        return Err(ApiError::bad_request("搜索词最多 80 个字"));
    }
    let site = app.account_site().await;
    let result = if keyword.is_empty() {
        let category = query.category.unwrap_or(Category::Real);
        match query.topic.as_deref() {
            Some(topic) => site.discover_topic(category, topic, page).await,
            None => site.discover(category, page).await,
        }
    } else {
        site.search(keyword, page).await
    };
    result.map(Json).map_err(ApiError::upstream)
}

#[derive(Deserialize)]
struct SearchKeyword {
    q: String,
}

async fn search_suggestions(
    State(app): State<App>,
    Query(query): Query<SearchKeyword>,
) -> ApiResult<Json<Vec<String>>> {
    let keyword = query.q.trim();
    if keyword.chars().count() > 80 {
        return Err(ApiError::bad_request("搜索词最多 80 个字"));
    }
    app.site
        .suggestions(keyword)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

async fn recent_searches(State(app): State<App>) -> ApiResult<Json<Vec<String>>> {
    app.store
        .recent_searches()
        .map(Json)
        .map_err(ApiError::storage)
}

async fn remember_search(
    State(app): State<App>,
    Json(query): Json<SearchKeyword>,
) -> ApiResult<StatusCode> {
    let keyword = query.q.trim();
    if keyword.is_empty() || keyword.chars().count() > 80 {
        return Err(ApiError::bad_request("请输入 1 到 80 个字的搜索词"));
    }
    app.store
        .remember_search(keyword.to_owned())
        .map_err(ApiError::storage)?;
    Ok(StatusCode::NO_CONTENT)
}

async fn clear_recent_searches(State(app): State<App>) -> ApiResult<StatusCode> {
    app.store
        .clear_recent_searches()
        .map_err(ApiError::storage)?;
    Ok(StatusCode::NO_CONTENT)
}

async fn episode_comments(
    State(app): State<App>,
    RoutePath((series, episode)): RoutePath<(String, String)>,
) -> ApiResult<impl IntoResponse> {
    if !valid_id(&series) || !valid_id(&episode) {
        return Err(ApiError::bad_request("分集编号无效"));
    }
    app.site
        .episode_comments(&series, &episode)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

#[derive(Deserialize)]
struct RankQuery {
    board: RankBoard,
    page: Option<u32>,
}

async fn rank(
    State(app): State<App>,
    Query(query): Query<RankQuery>,
) -> ApiResult<impl IntoResponse> {
    let page = query.page.unwrap_or(1);
    if !(1..=100).contains(&page) {
        return Err(ApiError::bad_request("页码无效"));
    }
    app.site
        .rank(query.board, page)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

async fn preferences(State(app): State<App>) -> ApiResult<Json<Preferences>> {
    app.store.preferences().map(Json).map_err(ApiError::storage)
}

async fn provider_status(State(app): State<App>) -> ApiResult<Json<serde_json::Value>> {
    match &app.provider {
        Some(store) => store.status().map(|state| Json(serde_json::json!({
            "enabled": true, "feed_configured": hongguo_playback::provider::ProviderStore::feed_url().is_some(),
            "state": state,
        }))).map_err(ApiError::storage),
        None => Ok(Json(serde_json::json!({"enabled": false, "feed_configured": false, "state": null}))),
    }
}

async fn update_provider(State(app): State<App>) -> ApiResult<Json<serde_json::Value>> {
    let store = app
        .provider
        .clone()
        .ok_or_else(|| ApiError::bad_request("此构建未配置播放规则发布公钥"))?;
    if hongguo_playback::provider::ProviderStore::feed_url().is_none() {
        return Err(ApiError::bad_request("此构建未配置 GitHub 规则渠道"));
    }
    let _permit = app
        .update_download
        .clone()
        .try_acquire_owned()
        .map_err(|_| ApiError(StatusCode::TOO_MANY_REQUESTS, "已有更新下载正在进行".into()))?;
    let route = app
        .store
        .preferences()
        .map_err(ApiError::storage)?
        .update_route;
    let revision = updates::stage_provider(store, route)
        .await
        .map_err(ApiError::upstream)?;
    Ok(Json(serde_json::json!({"installed_revision": revision})))
}

async fn check_update(State(app): State<App>) -> ApiResult<Json<Option<updates::Update>>> {
    updates::check(&app.site.media_client)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

#[derive(Deserialize)]
struct UpdateDownloadQuery {
    version: String,
}

async fn download_update(
    State(app): State<App>,
    Query(query): Query<UpdateDownloadQuery>,
) -> ApiResult<Response> {
    if semver::Version::parse(&query.version).is_err() {
        return Err(ApiError::bad_request("更新版本无效"));
    }
    let permit = app
        .update_download
        .try_acquire_owned()
        .map_err(|_| ApiError(StatusCode::TOO_MANY_REQUESTS, "已有更新下载正在进行".into()))?;
    let route = app
        .store
        .preferences()
        .map_err(ApiError::storage)?
        .update_route;
    let (mut file, installer) = updates::download(&app.site.media_client, &query.version, route)
        .await
        .map_err(ApiError::upstream)?;
    let stream = async_stream::stream! {
        let _permit = permit;
        let mut buffer = vec![0; 64 * 1024];
        loop {
            match file.read(&mut buffer).await {
                Ok(0) => break,
                Ok(size) => yield Ok::<_, std::io::Error>(Bytes::copy_from_slice(&buffer[..size])),
                Err(error) => { yield Err(error); break; }
            }
        }
    };
    Ok((
        [
            (header::CONTENT_TYPE, "application/octet-stream".to_owned()),
            (header::CONTENT_LENGTH, installer.size.to_string()),
            (
                header::CONTENT_DISPOSITION,
                format!("attachment; filename=\"{}\"", installer.name),
            ),
        ],
        Body::from_stream(stream),
    )
        .into_response())
}

async fn save_preferences(
    State(app): State<App>,
    Json(preferences): Json<Preferences>,
) -> ApiResult<Json<Preferences>> {
    preferences
        .validate()
        .map_err(|error| ApiError::bad_request(error.to_string()))?;
    tokio::task::spawn_blocking(move || app.store.set_preferences(preferences))
        .await
        .context("无法保存设置")
        .map_err(ApiError::storage)?
        .map_err(ApiError::storage)?;
    Ok(Json(preferences))
}

async fn account_status(State(app): State<App>) -> Json<AccountStatus> {
    Json(app.account.status().await)
}

#[derive(Deserialize)]
struct AccountStart {
    remember: bool,
}

async fn account_start(
    State(app): State<App>,
    Json(request): Json<AccountStart>,
) -> ApiResult<Json<AccountStatus>> {
    app.account
        .start_qr(request.remember)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

async fn account_cancel(State(app): State<App>) -> Json<AccountStatus> {
    Json(app.account.cancel().await)
}

async fn account_qr(State(app): State<App>, RoutePath(id): RoutePath<Uuid>) -> ApiResult<Response> {
    let (format, image) = app
        .account
        .image(id)
        .await
        .ok_or_else(|| ApiError(StatusCode::NOT_FOUND, "二维码已失效".to_owned()))?;
    Ok((
        [(header::CONTENT_TYPE, format)],
        Body::from(axum::body::Bytes::from_owner(image)),
    )
        .into_response())
}

async fn account_poll(
    State(app): State<App>,
    RoutePath(id): RoutePath<Uuid>,
) -> ApiResult<Json<AccountStatus>> {
    app.account
        .poll(id)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

async fn account_logout(State(app): State<App>) -> ApiResult<Json<AccountStatus>> {
    let mut sessions = app.sessions.lock().await;
    let status = app.account.logout().await.map_err(ApiError::storage)?;
    sessions.clear();
    Ok(Json(status))
}

#[derive(Serialize)]
struct PlaybackResume {
    episode: String,
    position: i64,
}

#[derive(Serialize)]
struct DetailResponse {
    #[serde(flatten)]
    detail: Detail,
    resume: Option<PlaybackResume>,
}

#[derive(Clone, Copy, Default, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum ResumeSource {
    #[default]
    All,
    Local,
    Account,
}

#[derive(Deserialize)]
struct DetailQuery {
    #[serde(default)]
    resume: ResumeSource,
}

async fn detail(
    State(app): State<App>,
    RoutePath(id): RoutePath<String>,
    Query(query): Query<DetailQuery>,
) -> ApiResult<impl IntoResponse> {
    if !valid_id(&id) {
        return Err(ApiError::bad_request("剧集编号无效"));
    }
    let site = app.account_site().await;
    let detail = app.detail(&site, &id).await.map_err(ApiError::upstream)?;
    let history = if query.resume == ResumeSource::Account {
        None
    } else {
        app.store.history_for(&id).map_err(ApiError::storage)?
    };
    let has_full = detail.episodes.iter().any(|episode| episode.full);
    let available: Vec<_> = detail
        .episodes
        .iter()
        .filter(|episode| episode.available && (!has_full || episode.full))
        .collect();
    let matched = history.as_ref().and_then(|entry| {
        let saved = detail
            .episodes
            .iter()
            .find(|episode| episode.id == entry.episode);
        let episode = match saved {
            Some(episode) => episode,
            None if entry.full_source => detail.episodes.get(entry.number.checked_sub(1)?)?,
            None => return None,
        };
        available
            .iter()
            .position(|candidate| candidate.id == episode.id && candidate.full == entry.full_source)
    });
    let position = history
        .as_ref()
        .map_or(0, |entry| i64::try_from(entry.position).unwrap_or(i64::MAX));
    let completed = history.as_ref().is_some_and(|entry| entry.completed);
    let cloud = if query.resume == ResumeSource::Local {
        None
    } else {
        cloud_library::cached_resume(&app, &id).await
    };
    let (matched, position, completed) = cloud
        .filter(|row| row.updated_at > 0 && position_is_newer(&history, row.updated_at))
        .and_then(|row| {
            let index = available
                .iter()
                .position(|episode| episode.full && episode.id == row.episode)
                .or_else(|| {
                    available
                        .iter()
                        .position(|episode| episode.full && episode.number == row.number)
                })?;
            Some((
                Some(index),
                i64::try_from(row.position).unwrap_or(i64::MAX),
                row.completed,
            ))
        })
        .unwrap_or((matched, position, completed));
    let resume =
        resume_target(available.len(), matched, position, completed).map(|target| PlaybackResume {
            episode: available[target.index].id.clone(),
            position: target.position,
        });
    Ok(Json(DetailResponse { detail, resume }))
}

fn position_is_newer(local: &Option<crate::library::History>, updated_at: u64) -> bool {
    local
        .as_ref()
        .is_none_or(|entry| !entry.full_source || updated_at > entry.updated_at)
}

#[derive(Deserialize)]
struct RelatedQuery {
    #[serde(default)]
    title: String,
}

async fn related_works(
    State(app): State<App>,
    RoutePath(id): RoutePath<String>,
    Query(query): Query<RelatedQuery>,
) -> ApiResult<impl IntoResponse> {
    if !valid_id(&id) {
        return Err(ApiError::bad_request("剧集编号无效"));
    }
    if query.title.chars().count() > 300 {
        return Err(ApiError::bad_request("剧集标题过长"));
    }
    app.social
        .related_in_season_order(&id, &query.title)
        .await
        .map(Json)
        .map_err(ApiError::upstream)
}

#[derive(Deserialize)]
struct ReservationQuery {
    online: bool,
}

#[derive(Deserialize)]
struct ReserveSelection {
    from: String,
    id: String,
}

#[derive(Clone, Copy, Serialize)]
#[serde(rename_all = "snake_case")]
enum ReservationStatus {
    Confirmed,
    Submitted,
    Unknown,
}

fn sign_in_required() -> ApiError {
    ApiError(StatusCode::UNAUTHORIZED, "请先登录红果账户".to_owned())
}

async fn reservations(
    State(app): State<App>,
    Query(query): Query<ReservationQuery>,
) -> ApiResult<Json<Vec<Reservation>>> {
    let (revision, cookie) = app.account.authorization().await;
    let cookie = cookie.ok_or_else(sign_in_required)?;
    let result = app.social.reservations(&cookie, query.online).await;
    if revision != app.account.authorization().await.0 {
        return Err(sign_in_required());
    }
    result.map(Json).map_err(ApiError::upstream)
}

async fn reserve(
    State(app): State<App>,
    Json(selection): Json<ReserveSelection>,
) -> ApiResult<Json<ReservationStatus>> {
    if !valid_id(&selection.from) || !selection.id.parse::<i64>().is_ok_and(|id| id > 0) {
        return Err(ApiError::bad_request("预约编号无效"));
    }
    let mut writes = app.reservation_writes.lock().await;
    let (revision, cookie) = app.account.authorization().await;
    let cookie = cookie.ok_or_else(sign_in_required)?;
    if writes.0 != revision {
        *writes = (revision, HashMap::new());
    }
    let states = &mut writes.1;
    let mut state = states.get(&selection.id).copied();
    if matches!(state, Some(ReservationStatus::Confirmed)) {
        return Ok(Json(ReservationStatus::Confirmed));
    }
    if state.is_none() {
        let related = app
            .social
            .related(&selection.from)
            .await
            .map_err(ApiError::upstream)?;
        let work = related
            .iter()
            .find(|work| work.upcoming && work.series.id == selection.id)
            .ok_or_else(|| ApiError::bad_request("这部作品当前不可预约"))?;
        let rows = app.social.reservations(&cookie, false).await;
        if revision != app.account.authorization().await.0 {
            return Err(sign_in_required());
        }
        if rows
            .map_err(ApiError::upstream)?
            .iter()
            .any(|row| row.matches(&selection.id))
        {
            states.insert(selection.id, ReservationStatus::Confirmed);
            return Ok(Json(ReservationStatus::Confirmed));
        }
        let request = app
            .social
            .prepare_reservation(&cookie, work)
            .await
            .map_err(ApiError::upstream)?;
        if revision != app.account.authorization().await.0 {
            return Err(sign_in_required());
        }
        // Preserve the write outcome across disconnected browser requests. Only an explicit
        // provider rejection makes another submission safe for the same account revision.
        states.insert(selection.id.clone(), ReservationStatus::Unknown);
        state = Some(match request.submit().await {
            Ok(()) => {
                states.insert(selection.id.clone(), ReservationStatus::Submitted);
                ReservationStatus::Submitted
            }
            Err(error) if error.is_explicit_rejection() => {
                states.remove(&selection.id);
                return Err(ApiError::upstream(error.into()));
            }
            Err(_) => ReservationStatus::Unknown,
        });
    }

    for attempt in 0..2 {
        if attempt > 0 {
            tokio::time::sleep(Duration::from_millis(750)).await;
        }
        if revision != app.account.authorization().await.0 {
            return Err(sign_in_required());
        }
        let rows = app.social.reservations(&cookie, false).await;
        if revision != app.account.authorization().await.0 {
            return Err(sign_in_required());
        }
        if rows.is_ok_and(|rows| rows.iter().any(|row| row.matches(&selection.id))) {
            states.insert(selection.id, ReservationStatus::Confirmed);
            return Ok(Json(ReservationStatus::Confirmed));
        }
    }
    Ok(Json(state.unwrap_or(ReservationStatus::Unknown)))
}

#[derive(Deserialize)]
struct DanmakuQuery {
    start: u64,
    duration: u64,
    cursor: Option<Uuid>,
}

#[derive(Serialize)]
struct DanmakuResponse {
    next_ms: u64,
    next_cursor: Option<Uuid>,
    items: Vec<Danmaku>,
}

async fn danmaku(
    State(app): State<App>,
    RoutePath(token): RoutePath<Uuid>,
    Query(query): Query<DanmakuQuery>,
) -> ApiResult<Json<DanmakuResponse>> {
    if query.start >= query.duration || query.duration > 86_400_000 {
        return Err(ApiError::bad_request("弹幕请求范围无效"));
    }
    let (series, episode, cancel, cursor) = {
        let sessions = app.sessions.lock().await;
        let session = sessions
            .iter()
            .find(|row| row.token == token && row.last_used.elapsed().as_secs() < 3600)
            .ok_or_else(ApiError::gone)?;
        let cursor = if let Some(id) = query.cursor {
            let (_, cursor) = session
                .danmaku_cursors
                .iter()
                .find(|(key, cursor)| {
                    *key == id
                        && cursor.matches_position(
                            &session.series.id,
                            &session.episode,
                            query.start,
                            query.duration,
                        )
                })
                .ok_or_else(|| ApiError::bad_request("弹幕续页已失效"))?;
            Some(cursor.clone())
        } else {
            None
        };
        (
            session.series.id.clone(),
            session.episode.clone(),
            session.cancel.clone(),
            cursor,
        )
    };
    let page = tokio::select! {
        biased;
        _ = cancel.cancelled() => return Err(ApiError::gone()),
        page = app.social.danmaku(&series, &episode, query.start, query.duration, cursor.as_ref()) => {
            page.map_err(ApiError::upstream)?
        }
    };
    let next_cursor = if let Some(cursor) = page.next_cursor {
        let mut sessions = app.sessions.lock().await;
        let session = sessions
            .iter_mut()
            .find(|row| row.token == token)
            .ok_or_else(ApiError::gone)?;
        let id = Uuid::new_v4();
        if session.danmaku_cursors.len() >= 8 {
            session.danmaku_cursors.pop_front();
        }
        session.danmaku_cursors.push_back((id, cursor));
        Some(id)
    } else {
        None
    };
    Ok(Json(DanmakuResponse {
        next_ms: page.next_ms,
        next_cursor,
        items: page.items,
    }))
}

async fn library(State(app): State<App>) -> ApiResult<impl IntoResponse> {
    app.store.read().map(Json).map_err(ApiError::storage)
}

async fn export_backup(State(app): State<App>) -> ApiResult<impl IntoResponse> {
    let library = app.store.read().map_err(ApiError::storage)?;
    let bytes = backup::encode(&library).map_err(ApiError::storage)?;
    Ok((
        [
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
            (
                header::CONTENT_DISPOSITION,
                "attachment; filename=\"hongguotv-library.json\"",
            ),
        ],
        bytes,
    ))
}

#[derive(Deserialize)]
struct ImportOptions {
    #[serde(default)]
    restore_settings: bool,
}

async fn import_backup(
    State(app): State<App>,
    Query(options): Query<ImportOptions>,
    bytes: Bytes,
) -> ApiResult<Json<backup::ImportCounts>> {
    let imported =
        backup::decode(&bytes).map_err(|error| ApiError::bad_request(error.to_string()))?;
    let mut counts = imported.counts();
    let playback = options
        .restore_settings
        .then(|| imported.playback_preferences())
        .transpose()
        .map_err(|error| ApiError::bad_request(error.to_string()))?;
    counts.preferences = tokio::task::spawn_blocking(move || {
        app.store.update(|library| {
            imported.merge(library);
            if let Some(settings) = playback {
                library.preferences.quality = settings.quality;
                library.preferences.speed = settings.speed;
                library.preferences.frame = settings.frame;
                library.preferences.rotation = settings.rotation;
                library.preferences.auto_next = settings.auto_next;
                library.preferences.show_progress = settings.show_progress;
            }
        })?;
        playback.map(|_| app.store.preferences()).transpose()
    })
    .await
    .context("无法导入备份")
    .map_err(ApiError::storage)?
    .map_err(ApiError::storage)?;
    Ok(Json(counts))
}

#[derive(Deserialize)]
struct SavedSeriesChange {
    id: String,
    saved: bool,
}

async fn favorite(
    State(app): State<App>,
    Json(change): Json<SavedSeriesChange>,
) -> ApiResult<StatusCode> {
    save_series(app, change, LibraryStore::set_favorite).await
}

async fn later(
    State(app): State<App>,
    Json(change): Json<SavedSeriesChange>,
) -> ApiResult<StatusCode> {
    save_series(app, change, LibraryStore::set_later).await
}

async fn save_series(
    app: App,
    change: SavedSeriesChange,
    update: fn(&LibraryStore, &str, Option<Series>) -> Result<()>,
) -> ApiResult<StatusCode> {
    if !valid_id(&change.id) {
        return Err(ApiError::bad_request("剧集编号无效"));
    }
    let series = if change.saved {
        Some(
            app.account_site()
                .await
                .series(&change.id)
                .await
                .map_err(ApiError::upstream)?,
        )
    } else {
        None
    };
    tokio::task::spawn_blocking(move || update(&app.store, &change.id, series))
        .await
        .context("无法保存剧集")
        .map_err(ApiError::storage)?
        .map_err(ApiError::storage)?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct Selection {
    series: String,
    episode: String,
    quality: Option<u16>,
    scope: Option<PlaybackScope>,
}

#[derive(Serialize)]
struct Playback {
    recoverable: bool,
    compatible: bool,
    token: Uuid,
    quality: u16,
    qualities: Vec<u16>,
    scope: PlaybackScope,
}

async fn play(
    State(app): State<App>,
    Json(selection): Json<Selection>,
) -> ApiResult<impl IntoResponse> {
    if !valid_id(&selection.series) || !valid_id(&selection.episode) {
        return Err(ApiError::bad_request("剧集编号无效"));
    }
    let _permit = app.prepares.try_acquire().map_err(|_| {
        ApiError(
            StatusCode::TOO_MANY_REQUESTS,
            "正在打开其他分集，请稍后重试".to_owned(),
        )
    })?;
    let (authorization, cookie) = app.account.authorization().await;
    let site = app.site.with_cookie(cookie);
    let detail = app
        .detail(&site, &selection.series)
        .await
        .map_err(ApiError::upstream)?;
    let episode_count = detail.episodes.len();
    let episode = detail
        .episodes
        .into_iter()
        .find(|row| row.id == selection.episode && row.available)
        .ok_or_else(|| ApiError::upstream(PreviewUnavailable.into()))?;
    let scope = selection.scope.unwrap_or(if episode.full {
        PlaybackScope::Full
    } else {
        PlaybackScope::Preview
    });
    let sources = match scope {
        PlaybackScope::Full => match app.sources.for_episode(&selection.series, &episode.id) {
            Some(ladder) => ladder.clone(),
            None => app
                .registered
                .ladder(&episode.id)
                .await
                .map_err(|error| ApiError::upstream(error.into()))?,
        },
        PlaybackScope::Preview => site
            .public_media(&selection.series, &episode.id)
            .await
            .map_err(ApiError::upstream)?,
    };
    let maximum = app.store.preferences().map_err(ApiError::storage)?.quality;
    let source = sources
        .clone()
        .select(maximum, selection.quality)
        .ok_or_else(|| ApiError::bad_request("本集暂未提供所选清晰度"))?;
    let client = match source.scope {
        PlaybackScope::Full => app.full_media.clone(),
        PlaybackScope::Preview => app.site.media_client.clone(),
    };
    let media = RemoteMp4::open_source(client, &source)
        .await
        .map_err(ApiError::upstream)?;
    let token = Uuid::new_v4();
    let mut sessions = app.sessions.lock().await;
    if authorization != app.account.authorization().await.0 {
        return Err(ApiError::gone());
    }
    sessions.retain(|row| row.last_used.elapsed().as_secs() < 3600);
    if sessions.len() == MAX_SESSIONS {
        sessions.pop_front();
    }
    let compatible_source = sources.avc_alternative(&source);
    let recoverable = compatible_source.is_some() || media.can_recover(&source);
    sessions.push_back(Session {
        token,
        series: detail.series,
        episode: episode.id,
        number: episode.number,
        episode_count,
        account_revision: authorization,
        last_cloud_upload: None,
        danmaku_cursors: VecDeque::new(),
        media: Arc::new(media),
        source: source.clone(),
        compatible_source,
        scope: source.scope,
        cancel: CancellationToken::new(),
        last_sequence: 0,
        last_used: Instant::now(),
    });
    Ok(Json(Playback {
        recoverable,
        compatible: false,
        token,
        quality: source.quality,
        qualities: source.qualities,
        scope: source.scope,
    }))
}

#[derive(Deserialize)]
struct RecoveryRequest {
    #[serde(default)]
    decoder: bool,
}

async fn recover(
    State(app): State<App>,
    RoutePath(token): RoutePath<Uuid>,
    choice: Option<Json<RecoveryRequest>>,
) -> ApiResult<Json<Playback>> {
    let _permit = app.prepares.try_acquire().map_err(|_| {
        ApiError(
            StatusCode::TOO_MANY_REQUESTS,
            "正在打开其他分集，请稍后重试".to_owned(),
        )
    })?;
    let (media, source, compatible_source, cancel) = {
        let sessions = app.sessions.lock().await;
        let current = sessions
            .iter()
            .find(|row| row.token == token)
            .ok_or_else(ApiError::gone)?;
        (
            current.media.clone(),
            current.source.clone(),
            current.compatible_source.clone(),
            current.cancel.clone(),
        )
    };
    let (media, source, compatible) = tokio::select! {
        biased;
        _ = cancel.cancelled() => return Err(ApiError::gone()),
        result = recover_source(&media, source, compatible_source, app.full_media.clone(), choice.is_some_and(|choice| choice.decoder)) =>
            result.map_err(ApiError::upstream)?,
    };
    let mut sessions = app.sessions.lock().await;
    let current = sessions
        .iter()
        .find(|row| row.token == token)
        .ok_or_else(ApiError::gone)?;
    if current.account_revision != app.account.authorization().await.0 {
        return Err(ApiError::gone());
    }
    let next = Session {
        token: Uuid::new_v4(),
        series: current.series.clone(),
        episode: current.episode.clone(),
        number: current.number,
        episode_count: current.episode_count,
        account_revision: current.account_revision,
        last_cloud_upload: current.last_cloud_upload,
        danmaku_cursors: VecDeque::new(),
        media: Arc::new(media),
        source,
        compatible_source: None,
        scope: current.scope,
        cancel: CancellationToken::new(),
        last_sequence: 0,
        last_used: Instant::now(),
    };
    let playback = Playback {
        recoverable: false,
        compatible,
        token: next.token,
        quality: next.source.quality,
        qualities: next.source.qualities.clone(),
        scope: next.scope,
    };
    if sessions.len() == MAX_SESSIONS
        && let Some(index) = sessions.iter().position(|row| row.token != token)
    {
        sessions.remove(index);
    }
    sessions.push_back(next);
    Ok(Json(playback))
}

async fn recover_source(
    media: &RemoteMp4,
    primary: SelectedSource,
    mut compatible: Option<SelectedSource>,
    client: reqwest::Client,
    decoder: bool,
) -> Result<(RemoteMp4, SelectedSource, bool)> {
    if decoder && let Some(candidate) = compatible.take() {
        match RemoteMp4::open_source(client.clone(), &candidate).await {
            Ok(media) => return Ok((media, candidate, true)),
            Err(error) if !media.can_recover(&primary) => return Err(error),
            Err(_) => {}
        }
    }
    match media.recover(&primary).await {
        Ok(media) => Ok((media, primary, false)),
        Err(error) => {
            let candidate = compatible.ok_or(error)?;
            let media = RemoteMp4::open_source(client, &candidate).await?;
            Ok((media, candidate, true))
        }
    }
}

async fn next_season(
    State(app): State<App>,
    RoutePath(token): RoutePath<Uuid>,
) -> ApiResult<Json<Option<hongguo_playback::social::RelatedWork>>> {
    let (series, cancel) = {
        let sessions = app.sessions.lock().await;
        let current = sessions
            .iter()
            .find(|row| row.token == token)
            .ok_or_else(ApiError::gone)?;
        if current.number != current.episode_count || current.scope != PlaybackScope::Full {
            return Ok(Json(None));
        }
        (current.series.clone(), current.cancel.clone())
    };
    tokio::select! {
        biased;
        _ = cancel.cancelled() => Err(ApiError::gone()),
        result = app.social.next_season(&series) => result.map(Json).map_err(ApiError::upstream),
    }
}

async fn stop(State(app): State<App>, RoutePath(token): RoutePath<Uuid>) -> StatusCode {
    app.sessions
        .lock()
        .await
        .retain(|session| session.token != token);
    StatusCode::NO_CONTENT
}

async fn progress(
    State(app): State<App>,
    RoutePath(token): RoutePath<Uuid>,
    Json(position): Json<WatchPosition>,
) -> ApiResult<StatusCode> {
    let mut sessions = app.sessions.lock().await;
    let session = sessions
        .iter_mut()
        .find(|session| session.token == token)
        .ok_or_else(ApiError::gone)?;
    if position.sequence <= session.last_sequence {
        return Ok(StatusCode::NO_CONTENT);
    }
    position
        .validate()
        .map_err(|error| ApiError::bad_request(error.to_string()))?;
    let sequence = position.sequence;
    let (series, episode, number, scope) = (
        session.series.clone(),
        session.episode.clone(),
        session.number,
        session.scope,
    );
    let upload = scope == PlaybackScope::Full
        && position.sync
        && position.position >= 500
        && app
            .store
            .preferences()
            .is_ok_and(|prefs| prefs.cloud_progress)
        && (position.flush
            || session
                .last_cloud_upload
                .is_none_or(|at| at.elapsed() >= Duration::from_secs(15)));
    let row = upload.then(|| hongguo_playback::social::CloudProgress {
        series: series.clone(),
        episode: episode.clone(),
        number,
        position: position.position,
        duration: position.duration,
        completed: position.completed,
        episode_count: session.episode_count,
        updated_at: crate::library::now_ms(),
    });
    let store = app.store.clone();
    tokio::task::spawn_blocking(move || store.record(&series, &episode, number, &position, scope))
        .await
        .context("无法保存播放进度")
        .map_err(ApiError::storage)?
        .map_err(ApiError::storage)?;
    session.last_sequence = sequence;
    session.last_used = Instant::now();
    let revision = session.account_revision;
    if row.is_some() {
        session.last_cloud_upload = Some(session.last_used);
    }
    drop(sessions);
    if let Some(row) = row {
        cloud_library::queue_progress(app, revision, row).await;
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn video(
    State(app): State<App>,
    RoutePath(token): RoutePath<Uuid>,
    method: Method,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let (media, cancel) = {
        let mut sessions = app.sessions.lock().await;
        let session = sessions
            .iter_mut()
            .find(|session| session.token == token)
            .ok_or_else(ApiError::gone)?;
        session.last_used = Instant::now();
        (session.media.clone(), session.cancel.clone())
    };
    let permit = app.readers.try_acquire_owned().map_err(|_| {
        ApiError(
            StatusCode::SERVICE_UNAVAILABLE,
            "视频缓冲繁忙，请重试".to_owned(),
        )
    })?;
    media::serve(&media, method, headers, cancel, permit)
        .await
        .map_err(ApiError::upstream)
}

#[cfg(test)]
mod monitor_tests {
    use super::*;

    #[test]
    fn lan_listener_requires_an_exact_origin_and_keeps_its_token() {
        assert!(MonitorConfig::new("0.0.0.0:9173".parse().unwrap(), None).is_err());
        for origin in [
            "http://*.example.test",
            "http://0.0.0.0:9173",
            "https://example.test/path",
            "https://user:pass@example.test",
            "https://example.test/?key=a",
        ] {
            assert!(
                MonitorConfig::new("0.0.0.0:9173".parse().unwrap(), Some(origin.into())).is_err()
            );
        }
        let configured = MonitorConfig::new(
            "0.0.0.0:9173".parse().unwrap(),
            Some("http://192.168.1.10:9173/".into()),
        )
        .unwrap();
        assert_eq!(
            configured.origin.as_deref(),
            Some("http://192.168.1.10:9173")
        );
        let dir = tempfile::tempdir().unwrap();
        let token = monitor_token(dir.path()).unwrap();
        assert_eq!(monitor_token(dir.path()).unwrap(), token);
        std::fs::write(dir.path().join("monitor-token"), "damaged").unwrap();
        assert!(monitor_token(dir.path()).is_err());
    }

    #[tokio::test]
    async fn monitor_has_a_stable_private_url_and_no_account_or_player_routes() {
        let dir = tempfile::tempdir().unwrap();
        let reserve = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = reserve.local_addr().unwrap();
        drop(reserve);
        let service = start_monitor(dir.path(), MonitorConfig::new(address, None).unwrap())
            .await
            .unwrap();
        let url = service.url.clone();
        let scope = url.strip_suffix("health.html").unwrap();
        let http = reqwest::Client::new();
        assert_eq!(
            http.get(&url).send().await.unwrap().status(),
            StatusCode::OK
        );
        assert_eq!(
            http.get(format!("{scope}api/health"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::OK
        );
        for path in [
            "index.html",
            "api/account",
            "api/library",
            "api/catalog",
            "api/provider",
        ] {
            assert_eq!(
                http.get(format!("{scope}{path}"))
                    .send()
                    .await
                    .unwrap()
                    .status(),
                StatusCode::NOT_FOUND
            );
        }
        assert_eq!(
            http.post(format!("{scope}api/play"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            http.get(&url)
                .header("Host", "attacker.invalid")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.post(format!("{scope}api/health/runs"))
                .header("Origin", "https://attacker.invalid")
                .header("Content-Type", "application/json")
                .body("{}")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.get(format!("http://{address}/health.html"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::NOT_FOUND
        );
        service.shutdown().await;
        let restarted = start_monitor(dir.path(), MonitorConfig::new(address, None).unwrap())
            .await
            .unwrap();
        assert_eq!(restarted.url, url);
        restarted.shutdown().await;
    }
}

#[cfg(test)]
mod public_status_tests {
    use super::*;
    #[test]
    fn public_origin_is_explicit_https_and_separate_from_admin_host() {
        let config = || {
            MonitorConfig::new(
                "127.0.0.1:9173".parse().unwrap(),
                Some("http://192.168.1.10:9173".into()),
            )
            .unwrap()
        };
        for bad in [
            "http://status.example.test",
            "https://*.example.test",
            "https://status.example.test/status/",
            "https://user:secret@status.example.test",
            "https://status.example.test/?token=secret",
            "https://192.168.1.10:9173",
        ] {
            assert!(
                config().with_public_origin(Some(bad.into())).is_err(),
                "accepted {bad}"
            );
        }
        assert!(
            MonitorConfig::new("127.0.0.1:9173".parse().unwrap(), None)
                .unwrap()
                .with_public_origin(Some("https://127.0.0.1:9173".into()))
                .is_err()
        );
        assert!(
            config()
                .with_public_origin(Some(String::new()))
                .unwrap()
                .public_origin
                .is_none()
        );
        assert_eq!(
            config()
                .with_public_origin(Some("https://status.example.test:9464/".into()))
                .unwrap()
                .public_origin
                .as_deref(),
            Some("https://status.example.test:9464")
        );
    }
    #[tokio::test]
    async fn public_reads_are_redacted_and_public_host_cannot_access_admin_even_with_token() {
        let dir = tempfile::tempdir().unwrap();
        let reserve = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = reserve.local_addr().unwrap();
        drop(reserve);
        let config = MonitorConfig::new(address, None)
            .unwrap()
            .with_public_origin(Some("https://status.example.test".into()))
            .unwrap();
        let service = start_monitor(dir.path(), config).await.unwrap();
        let admin_scope = service.url.strip_suffix("health.html").unwrap();
        let token = monitor_token(dir.path()).unwrap();
        let http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap();
        let private_settings=http.post(format!("{admin_scope}api/health/settings")).header("Origin",format!("http://{address}")).header("Content-Type","application/json").body(serde_json::json!({"enabled":false,"daily_time":"09:00","series_ids":["123"],"webhook":{"enabled":false,"url":"https://private-hook.example/secret-path?token=secret-token","headers":{"Authorization":"Bearer secret-header"}}}).to_string()).send().await.unwrap();
        assert_eq!(private_settings.status(), StatusCode::OK);
        let public_api = format!("http://{address}/status/api/health");
        for public_host in [false, true] {
            let mut request = http.get(&public_api);
            if public_host {
                request = request
                    .header("Host", "status.example.test")
                    .header("Origin", "https://status.example.test");
            }
            let response = request.send().await.unwrap();
            assert_eq!(response.status(), StatusCode::OK);
            assert!(
                response
                    .headers()
                    .get("Access-Control-Allow-Origin")
                    .is_none()
            );
            let text = response.text().await.unwrap();
            let body: serde_json::Value = serde_json::from_str(&text).unwrap();
            for forbidden in [
                "webhook",
                "delivery",
                "storage_error",
                "Authorization",
                "secret-",
                "private-hook",
                "last_webhook_test",
                &token,
            ] {
                assert!(!text.contains(forbidden), "public API leaked {forbidden}");
            }
            assert_eq!(body["settings"]["daily_time"], "09:00");
            assert!(body["settings"].get("series_ids").is_none());
        }
        let head = http
            .head(&public_api)
            .header("Host", "status.example.test")
            .send()
            .await
            .unwrap();
        assert_eq!(head.status(), StatusCode::OK);
        assert!(head.bytes().await.unwrap().is_empty());
        for asset_path in [
            "/status/",
            "/status/status.js",
            "/status/status.css",
            "/status/logo.png",
        ] {
            let response = http
                .get(format!("http://{address}{asset_path}"))
                .header("Host", "status.example.test")
                .send()
                .await
                .unwrap();
            assert_eq!(response.status(), StatusCode::OK);
            let bytes = response.bytes().await.unwrap();
            assert!(!String::from_utf8_lossy(&bytes).contains(&token));
        }
        for path in [
            "api/health",
            "api/health/settings",
            "api/health/runs",
            "api/health/webhook/test",
            "api/health/webhook/retry",
        ] {
            for method in [
                reqwest::Method::POST,
                reqwest::Method::PUT,
                reqwest::Method::DELETE,
                reqwest::Method::OPTIONS,
            ] {
                let response = http
                    .request(method, format!("http://{address}/status/{path}"))
                    .header("Host", "status.example.test")
                    .header("Origin", "https://status.example.test")
                    .header("Content-Type", "application/json")
                    .body("{}")
                    .send()
                    .await
                    .unwrap();
                assert_eq!(response.status(), StatusCode::METHOD_NOT_ALLOWED);
            }
        }
        for path in [
            "health.html",
            "api/health",
            "api/health/settings",
            "api/health/webhook/test",
        ] {
            assert_eq!(
                http.get(format!("{admin_scope}{path}"))
                    .header("Host", "status.example.test")
                    .send()
                    .await
                    .unwrap()
                    .status(),
                StatusCode::FORBIDDEN
            );
            assert_eq!(
                http.post(format!("{admin_scope}{path}"))
                    .header("Host", "status.example.test")
                    .body("{}")
                    .send()
                    .await
                    .unwrap()
                    .status(),
                StatusCode::FORBIDDEN
            );
        }
        assert_eq!(
            http.get(&public_api)
                .header("Host", "attacker.invalid")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.get(&public_api)
                .header("Host", "status.example.test")
                .header("Origin", "https://attacker.invalid")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.get(format!("{admin_scope}api/health"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::OK
        );
        service.shutdown().await;
    }
}
