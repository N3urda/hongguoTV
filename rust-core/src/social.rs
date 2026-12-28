// SPDX-License-Identifier: GPL-3.0-only
//! Reading-plan works, account reservations, and anonymous timed comments.
use std::{
    collections::{BTreeMap, HashSet, VecDeque},
    io::Write,
    sync::Arc,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use flate2::{Compression, write::GzEncoder};
use reqwest::{
    Client, RequestBuilder, Url,
    header::{COOKIE, HeaderValue},
};
use serde::Serialize;
use serde_json::{Value, json};
use tokio::sync::Mutex;

use crate::{
    catalog_rules::danmaku::{danmaku_body, parse_danmaku, valid_window},
    catalog_rules::{boolean, cover, number, string, unsigned},
    registered::{Device, RegisteredSource, now_ms},
    source::{ResponseReadError, read_response_limited, valid_id},
    v5::Signer,
    web::{Series, parse_episode_directory},
};

#[path = "cloud_library.rs"]
mod cloud_library;
#[path = "discovery.rs"]
mod discovery;
pub use discovery::{DiscoveryCursor, DiscoveryGroup, valid_discovery_filters};
#[path = "seasons.rs"]
mod seasons;
pub use crate::catalog_rules::danmaku::Danmaku;
pub use cloud_library::{CloudFavorite, CloudProgress};

const ACCOUNT_ORIGIN: &str = "https://api5-normal-sinfonlinea.fqnovel.com";
const COMMENTS_ORIGIN: &str = "https://api5-normal-sinfonlineb.fqnovel.com";
const RESPONSE_LIMIT: usize = 2 * 1024 * 1024;

#[derive(Clone, Serialize)]
pub struct RelatedWork {
    pub series: Series,
    pub upcoming: bool,
    pub season: String,
    pub season_index: u32,
}

#[derive(Clone, Serialize)]
pub struct Reservation {
    pub series: Series,
    pub scheduled_at: u64,
    pub expected: String,
}

impl Reservation {
    pub fn matches(&self, id: &str) -> bool {
        self.series.id == id || self.series.id.strip_prefix("reservation:") == Some(id)
    }
}

#[derive(Clone)]
pub struct DanmakuPage {
    pub next_ms: u64,
    pub next_cursor: Option<DanmakuCursor>,
    pub items: Vec<Danmaku>,
}

/// Continue a timed comment stream using the original episode and anonymous session.
#[derive(Clone, PartialEq, Eq)]
pub struct DanmakuCursor {
    series: String,
    episode: String,
    start: u64,
    duration: u64,
    upstream_cursor: String,
    device: Arc<Device>,
}

impl DanmakuCursor {
    pub fn matches_position(&self, series: &str, episode: &str, start: u64, duration: u64) -> bool {
        self.series == series
            && self.episode == episode
            && self.start == start
            && self.duration == duration
    }
}

#[derive(Clone, PartialEq, Eq)]
struct CommentKey {
    series: String,
    episode: String,
    start: u64,
    duration: u64,
    cursor: Option<DanmakuCursor>,
}

type Cache<K, V> = Mutex<VecDeque<(K, Instant, V)>>;

pub struct Social {
    registered: Arc<RegisteredSource>,
    client: Client,
    signer: Signer,
    related: Cache<String, Vec<RelatedWork>>,
    comments: Cache<CommentKey, DanmakuPage>,
}

impl Social {
    pub fn new(registered: Arc<RegisteredSource>) -> Result<Self> {
        Ok(Self {
            registered,
            client: Client::builder()
                .https_only(true)
                .redirect(reqwest::redirect::Policy::none())
                .retry(reqwest::retry::never())
                .connect_timeout(Duration::from_secs(4))
                .timeout(Duration::from_secs(8))
                .build()
                .context("无法初始化预约与弹幕连接")?,
            signer: Signer::new(now_ms()),
            related: Mutex::default(),
            comments: Mutex::default(),
        })
    }

    pub(crate) async fn episode_directory(
        &self,
        series: &str,
        expected: u64,
    ) -> Result<Vec<String>> {
        let device = self.registered.identity().await?;
        let mut values = profile(&device, "71332", "7.1.3.32");
        add(&mut values, [("book_id", series), ("need_version", "true")]);
        let mut failure = anyhow!("完整分集接口未返回数据");
        for origin in [ACCOUNT_ORIGIN, COMMENTS_ORIGIN] {
            let url = format!("{origin}/reading/bookapi/directory/all_items/v/");
            let request = self.signed(&url, values.clone(), None, "71332", false)?;
            match response_json(request, "完整分集").await {
                Ok(root) => match parse_episode_directory(&root, expected) {
                    Ok(ids) => return Ok(ids),
                    Err(error) => failure = error,
                },
                Err(error)
                    if matches!(
                        error.kind(),
                        ProviderErrorKind::RetryLater
                            | ProviderErrorKind::HttpStatus(401 | 403 | 429)
                    ) =>
                {
                    return Err(error.into());
                }
                Err(error) => failure = error.into(),
            }
        }
        Err(failure).context("完整分集暂不可用，请稍后重试")
    }

    pub async fn related(&self, series: &str) -> Result<Vec<RelatedWork>> {
        ensure!(valid_id(series), "剧集编号无效");
        let key = series.to_owned();
        if let Some(works) = cached(&self.related, &key, 300).await {
            return Ok(works);
        }
        let device = self.registered.identity().await?;
        let mut values = profile(&device, "72232", "7.2.2.32");
        add(
            &mut values,
            [
                ("scene", "10"),
                ("from", "detail_page_more_related"),
                ("book_id", series),
                ("new_search_middle_page", "false"),
                ("bookstore_tab_type", "0"),
                ("query_history_removed", "false"),
                ("user_is_login", "0"),
                ("bookstore_tab", "0"),
                ("search_middle_page_version", "0"),
                ("pad_column_detail", "0"),
                ("hot_word_exchange", "false"),
                ("device_level", "3"),
                ("limit", "0"),
                ("offset", "0"),
                ("is_horizontal_screen", "false"),
                ("reader_single_col_from_ip_strategy", "false"),
            ],
        );
        for host in [
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        ] {
            let url = format!("https://{host}/reading/bookapi/plan/v:version/");
            let request = self.signed(&url, values.clone(), None, "72232", false)?;
            let reply = response(request, "相关作品").await;
            if let Err(error) = &reply
                && matches!(
                    error.kind(),
                    ProviderErrorKind::RetryLater | ProviderErrorKind::HttpStatus(401 | 403 | 429)
                )
            {
                return Err((*error).into());
            }
            if let Ok(root) = reply
                && let Ok(works) = parse_related(&root, series)
            {
                remember(&self.related, key, works.clone(), 24).await;
                return Ok(works);
            }
        }
        bail!("相关作品暂时无法加载，请重试")
    }

    pub async fn next_season(&self, current: &Series) -> Result<Option<RelatedWork>> {
        let related = self.related(&current.id).await?;
        Ok(seasons::following(current, &related).cloned())
    }

    pub async fn related_in_season_order(
        &self,
        series: &str,
        title: &str,
    ) -> Result<Vec<RelatedWork>> {
        let mut works = self.related(series).await?;
        if !title.trim().is_empty() {
            seasons::order(title, &mut works);
        }
        Ok(works)
    }

    pub async fn reservations(
        &self,
        cookie: &HeaderValue,
        online: bool,
    ) -> Result<Vec<Reservation>> {
        let device = self.registered.identity().await?;
        let mut values = profile(&device, "72232", "7.2.2.32");
        add(
            &mut values,
            [
                ("offset", "0"),
                ("limit", "20"),
                ("is_online", if online { "true" } else { "false" }),
                ("tab_type", "13"),
                ("subscribe_order_type", "0"),
                ("swipe_type", "0"),
                ("need_calendar_schema", "false"),
                ("subscribe_offset", "0"),
            ],
        );
        let request = self
            .signed(
                &format!("{ACCOUNT_ORIGIN}/reading/user/subscribe/list/v0/"),
                values,
                None,
                "72232",
                false,
            )?
            .header(COOKIE, cookie.clone());
        parse_reservations(&response(request, "预约列表").await?, online)
    }

    pub async fn prepare_reservation(
        &self,
        cookie: &HeaderValue,
        work: &RelatedWork,
    ) -> Result<ReservationRequest> {
        let id = work
            .series
            .id
            .parse::<i64>()
            .ok()
            .filter(|id| *id > 0)
            .filter(|_| work.upcoming)
            .ok_or_else(|| anyhow!("预约编号无效"))?;
        let device = self.registered.identity().await?;
        let payload = json!({"item_id": id, "item_type": 3, "op_type": 1, "subscribe_source": 0});
        let mut gzip = GzEncoder::new(Vec::new(), Compression::default());
        gzip.write_all(&serde_json::to_vec(&payload)?)?;
        let request = self
            .signed(
                &format!("{ACCOUNT_ORIGIN}/reading/bookapi/search/uncover_subscribe/v1/"),
                profile(&device, "73932", "7.3.9.32"),
                Some(gzip.finish()?),
                "71332",
                false,
            )?
            .header(COOKIE, cookie.clone())
            .header("Content-Encoding", "gzip");
        Ok(ReservationRequest(request))
    }

    pub async fn danmaku(
        &self,
        series: &str,
        episode: &str,
        start: u64,
        duration: u64,
        cursor: Option<&DanmakuCursor>,
    ) -> Result<DanmakuPage> {
        ensure!(
            valid_id(series) && valid_id(episode) && valid_window(start, duration),
            "弹幕请求范围无效"
        );
        ensure!(
            cursor.is_none_or(|cursor| cursor.matches_position(series, episode, start, duration)),
            "弹幕续页与当前播放位置不匹配"
        );
        let key = CommentKey {
            series: series.into(),
            episode: episode.into(),
            start,
            duration,
            cursor: cursor.cloned(),
        };
        if let Some(page) = cached(&self.comments, &key, 60).await {
            return Ok(page);
        }
        let device = match cursor {
            Some(cursor) => cursor.device.clone(),
            None => self.registered.identity().await?,
        };
        let upstream_cursor = cursor.map_or("", |cursor| cursor.upstream_cursor.as_str());
        let payload = danmaku_body(series, episode, start, duration, upstream_cursor);
        let mut request = self
            .signed(
                &format!("{COMMENTS_ORIGIN}/novel/commentapi/comment/list/{episode}/v1/"),
                profile(&device, "74332", "7.4.3.32"),
                Some(serde_json::to_vec(&payload)?),
                "74332",
                true,
            )?
            .header("Comment-Source", "601")
            .header("Server-Channel", "1000");
        if let Some(cookie) = &device.cookie {
            request = request.header(COOKIE, cookie.clone());
        }
        let window = parse_danmaku(&response(request, "弹幕").await?, episode, start, duration)?;
        let page = DanmakuPage {
            next_ms: window.end_ms,
            items: window.items,
            next_cursor: window.continuation.map(|upstream_cursor| DanmakuCursor {
                series: series.into(),
                episode: episode.into(),
                start: window.end_ms,
                duration,
                upstream_cursor,
                device,
            }),
        };
        remember(&self.comments, key, page.clone(), 64).await;
        Ok(page)
    }

    fn signed(
        &self,
        base: &str,
        values: BTreeMap<String, String>,
        body: Option<Vec<u8>>,
        version: &str,
        comment: bool,
    ) -> Result<RequestBuilder> {
        let (query, headers) =
            self.signer
                .sign_legacy(values, body.as_deref(), now_ms(), comment)?;
        let mut url = Url::parse(base)?;
        url.set_query(Some(&query));
        let mut request = if let Some(body) = body {
            self.client
                .post(url)
                .header("Content-Type", "application/json; charset=utf-8")
                .body(body)
        } else {
            self.client.get(url)
        };
        let mut agent = format!(
            "com.phoenix.read/{version} (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3"
        );
        if version == "71332" {
            agent.push_str(
                "; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08",
            );
        }
        agent.push(')');
        request = request
            .header("Accept", "application/json")
            .header("User-Agent", agent);
        for (name, value) in headers {
            request = request.header(name, value);
        }
        Ok(request)
    }
}

pub struct ReservationRequest(RequestBuilder);

impl ReservationRequest {
    /// Treat failures other than an explicit rejection as an uncertain write.
    pub async fn submit(self) -> Result<(), ProviderError> {
        response(self.0, "预约").await.map(|_| ())
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum ProviderErrorKind {
    Network,
    Timeout,
    HttpStatus(u16),
    RetryLater,
    EmptyResponse,
    ResponseTooLarge,
    InvalidResponse,
    MissingStatus,
    Rejected(i64),
}

/// A signed API failure with a static operation label and no request URL or response body.
#[derive(Clone, Copy, Debug)]
pub struct ProviderError {
    operation: &'static str,
    kind: ProviderErrorKind,
}

impl ProviderError {
    pub fn kind(&self) -> ProviderErrorKind {
        self.kind
    }

    /// True only when an upstream response explicitly reported a business rejection.
    pub fn is_explicit_rejection(&self) -> bool {
        matches!(self.kind, ProviderErrorKind::Rejected(_))
    }
}

impl std::fmt::Display for ProviderError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        use ProviderErrorKind::*;
        let operation = self.operation;
        match self.kind {
            Network => write!(f, "{operation}连接失败"),
            Timeout => write!(f, "{operation}请求超时"),
            HttpStatus(status) => write!(f, "{operation}读取失败（HTTP {status}）"),
            RetryLater => write!(f, "{operation}接口要求稍后重试"),
            EmptyResponse => write!(f, "{operation}返回空响应"),
            ResponseTooLarge => write!(f, "{operation}响应超过大小限制"),
            InvalidResponse => write!(f, "{operation}响应格式无效"),
            MissingStatus => write!(f, "{operation}响应缺少状态"),
            Rejected(code) => write!(f, "{operation}接口暂不可用（错误码 {code}）"),
        }
    }
}

impl std::error::Error for ProviderError {}

async fn response(
    request: RequestBuilder,
    operation: &'static str,
) -> Result<Value, ProviderError> {
    use ProviderErrorKind::*;
    let error = |kind| ProviderError { operation, kind };
    let root = response_json(request, operation).await?;
    let code = number(&root["code"]).ok_or_else(|| error(MissingStatus))?;
    if code != 0 {
        return Err(error(Rejected(code)));
    }
    Ok(root)
}

async fn response_json(
    request: RequestBuilder,
    operation: &'static str,
) -> Result<Value, ProviderError> {
    use ProviderErrorKind::*;
    let error = |kind| ProviderError { operation, kind };
    let reply = request.send().await.map_err(|failure| {
        error(if failure.is_timeout() {
            Timeout
        } else {
            Network
        })
    })?;
    if !reply.status().is_success() {
        return Err(error(HttpStatus(reply.status().as_u16())));
    }
    if reply.headers().contains_key(reqwest::header::RETRY_AFTER) {
        return Err(error(RetryLater));
    }
    let bytes = read_response_limited(reply, RESPONSE_LIMIT)
        .await
        .map_err(|failure| {
            error(match failure {
                ResponseReadError::Network => Network,
                ResponseReadError::Timeout => Timeout,
                ResponseReadError::TooLarge => ResponseTooLarge,
            })
        })?;
    if bytes.iter().all(u8::is_ascii_whitespace) {
        return Err(error(EmptyResponse));
    }
    let root: Value = serde_json::from_slice(&bytes).map_err(|_| error(InvalidResponse))?;
    if !root.is_object() {
        return Err(error(InvalidResponse));
    }
    Ok(root)
}

fn add<'a>(
    values: &mut BTreeMap<String, String>,
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
) {
    values.extend(items.into_iter().map(|(k, v)| (k.to_owned(), v.to_owned())));
}

fn profile(device: &Device, code: &str, version: &str) -> BTreeMap<String, String> {
    let mut values = BTreeMap::new();
    add(
        &mut values,
        [
            ("iid", device.install_id.as_str()),
            ("device_id", device.device_id.as_str()),
            ("cdid", device.cdid.as_str()),
            ("ac", "wifi"),
            ("channel", "update_64"),
            ("aid", "8662"),
            ("app_name", "novelread"),
            ("version_code", code),
            ("version_name", version),
            ("device_platform", "android"),
            ("os", "android"),
            ("ssmix", "a"),
            ("device_type", "25053RT47C"),
            ("device_brand", "Redmi"),
            ("language", "zh"),
            ("os_api", "36"),
            ("os_version", "16"),
            ("manifest_version_code", code),
            ("resolution", "1280*2772"),
            ("dpi", "520"),
            ("update_version_code", code),
            ("host_abi", "arm64-v8a"),
            ("dragon_device_type", "phone"),
            ("pv_player", code),
            ("compliance_status", "0"),
            ("need_personal_recommend", "1"),
            ("player_so_load", "1"),
            ("is_android_pad_screen", "0"),
        ],
    );
    values
}

async fn cached<K: PartialEq, V: Clone>(cache: &Cache<K, V>, key: &K, seconds: u64) -> Option<V> {
    cache
        .lock()
        .await
        .iter()
        .rev()
        .find(|(entry, stamp, _)| entry == key && stamp.elapsed() < Duration::from_secs(seconds))
        .map(|(_, _, value)| value.clone())
}

async fn remember<K: PartialEq, V>(cache: &Cache<K, V>, key: K, value: V, limit: usize) {
    let mut rows = cache.lock().await;
    rows.retain(|(entry, _, _)| *entry != key);
    if rows.len() >= limit {
        rows.pop_front();
    }
    rows.push_back((key, Instant::now(), value));
}

fn first(values: &[&Value]) -> String {
    values
        .iter()
        .map(|value| string(value))
        .find(|value| !value.is_empty())
        .unwrap_or_default()
}

fn parse_related(root: &Value, current: &str) -> Result<Vec<RelatedWork>> {
    let cells = root["data"].as_array().context("相关作品数据格式已变化")?;
    let mut seen = HashSet::new();
    let mut result = Vec::new();
    for row in cells
        .iter()
        .filter(|cell| number(&cell["show_type"]) == Some(547) || cell["cell_name"] == "相关作品")
        .flat_map(|cell| cell["video_data"].as_array().into_iter().flatten())
    {
        let id = string(&row["series_id"]);
        let title = string(&row["title"]);
        let kind = number(&row["content_type"]);
        let upcoming = kind == Some(1007);
        let episodes = unsigned(&row["episode_cnt"]).unwrap_or_default();
        if id == current
            || !valid_id(&id)
            || title.is_empty()
            || (!upcoming
                && (kind != Some(1004)
                    || episodes == 0
                    || boolean(&row["disable_play"]) == Some(true)))
            || !seen.insert(id.clone())
        {
            continue;
        }
        let season_index = unsigned(&row["season_index"])
            .and_then(|n| u32::try_from(n).ok())
            .unwrap_or_default();
        let mut season = string(&row["tag_info"]["text"]);
        if season.is_empty() && season_index > 0 {
            season = format!("第{season_index}季");
        }
        result.push(RelatedWork {
            upcoming,
            season,
            season_index,
            series: Series {
                id,
                title,
                cover: cover(&string(&row["cover"])),
                description: string(&row["video_desc"]),
                badge: if upcoming {
                    "待上线".into()
                } else {
                    format!("全 {episodes} 集")
                },
                tags: Vec::new(),
            },
        });
    }
    result.sort_by_key(|work| {
        if work.season_index == 0 {
            u32::MAX
        } else {
            work.season_index
        }
    });
    Ok(result)
}

fn parse_reservations(root: &Value, online: bool) -> Result<Vec<Reservation>> {
    let rows = match root["data"].get("subscribe_items") {
        Some(Value::Null) => return Ok(Vec::new()),
        Some(Value::Array(rows)) => rows,
        _ => bail!("预约列表格式已变化，请稍后重试"),
    };
    let mut seen = HashSet::new();
    let mut result = Vec::new();
    for row in rows {
        let nested = row
            .get("subscribe_data")
            .filter(|value| value.is_object())
            .or_else(|| row.get("video_data").filter(|value| value.is_object()));
        let video = nested.unwrap_or(row);
        let mut id = first(&[&video["series_id"], &row["series_id"], &row["book_id"]]);
        if !valid_id(&id) {
            let item = string(&row["item_id"]);
            if online || nested.is_some() || !valid_id(&item) {
                continue;
            }
            id = format!("reservation:{item}");
        }
        let title = first(&[
            &row["series_title"],
            &video["title"],
            &video["book_name"],
            &row["name"],
        ]);
        if title.is_empty()
            || boolean(&row["is_online"]).is_some_and(|value| value != online)
            || !seen.insert(id.clone())
        {
            continue;
        }
        let stamp = unsigned(&row["schedule_publish_time"]).unwrap_or_default();
        let scheduled_at = if (1..=9_999_999_999).contains(&stamp) {
            stamp * 1000
        } else {
            stamp
        };
        let episodes = [
            &video["episode_cnt"],
            &video["total_episode_count"],
            &row["episode_cnt"],
        ]
        .into_iter()
        .filter_map(unsigned)
        .find(|count| *count > 0);
        let badge = match (online, episodes) {
            (false, _) => "待上线".into(),
            (true, Some(count)) => format!("全 {count} 集"),
            (true, None) => "已上线".into(),
        };
        result.push(Reservation {
            scheduled_at,
            expected: string(&row["expected_rec_text"]),
            series: Series {
                id,
                title,
                badge,
                cover: cover(&first(&[
                    &row["series_cover_url"],
                    &video["cover"],
                    &video["cover_url"],
                    &video["thumb_url"],
                ])),
                description: first(&[&video["video_desc"], &row["abstract"], &row["item_desc"]]),
                tags: Vec::new(),
            },
        });
    }
    ensure!(
        rows.is_empty() || !result.is_empty(),
        "预约条目格式已变化，请稍后重试"
    );
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn reservation_write_distinguishes_rejection_from_unconfirmed_outcomes() {
        use ProviderErrorKind::*;
        use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

        let client = Client::builder()
            .no_proxy()
            .retry(reqwest::retry::never())
            .timeout(Duration::from_secs(2))
            .build()
            .unwrap();
        for (status, headers, body, expected) in [
            (200, "", r#"{"code":0}"#, None),
            (
                200,
                "",
                r#"{"code":"10403","message":"sensitive-reply"}"#,
                Some(Rejected(10403)),
            ),
            (503, "", r#"{"code":10403}"#, Some(HttpStatus(503))),
            (429, "", "", Some(HttpStatus(429))),
            (200, "Retry-After: 10\r\n", "", Some(RetryLater)),
            (200, "", "", Some(EmptyResponse)),
            (200, "", "{", Some(InvalidResponse)),
            (200, "", "{}", Some(MissingStatus)),
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let url = format!(
                "http://{}/reserve?device_id=sensitive-url",
                listener.local_addr().unwrap()
            );
            let server = tokio::spawn(async move {
                let (socket, _) = listener.accept().await.unwrap();
                let mut request = BufReader::new(socket);
                let mut line = String::new();
                request.read_line(&mut line).await.unwrap();
                assert!(line.starts_with("POST /reserve?"));
                loop {
                    line.clear();
                    assert_ne!(request.read_line(&mut line).await.unwrap(), 0);
                    if line == "\r\n" {
                        break;
                    }
                }
                let mut payload = [0; 2];
                request.read_exact(&mut payload).await.unwrap();
                assert_eq!(&payload, b"{}");
                let reply = format!(
                    "HTTP/1.1 {status} Fixture\r\n{headers}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len(),
                );
                request.get_mut().write_all(reply.as_bytes()).await.unwrap();
            });
            let failure = ReservationRequest(client.post(url).body("{}"))
                .submit()
                .await
                .err();
            server.await.unwrap();
            assert_eq!(failure.map(|error| error.kind()), expected);
            if let Some(error) = failure {
                assert_eq!(
                    error.is_explicit_rejection(),
                    matches!(expected, Some(Rejected(_)))
                );
                assert!(!format!("{error:?} {error}").contains("sensitive-"));
            }
        }
    }

    #[test]
    fn related_work_only_exposes_actions_for_supported_types() {
        let root = json!({"code": 0, "data": [
            {"show_type": 123, "video_data": [{"series_id": "999", "title": "其他栏目", "content_type": 1007}]},
            {"show_type": 547, "video_data": [
                {"series_id": 111, "title": "当前", "content_type": 1004, "episode_cnt": 14},
                {"series_id": 333, "title": "第三季", "content_type": 1007, "season_index": 3},
                {"series_id": "222", "title": "第二季", "content_type": "1004", "episode_cnt": 20, "season_index": 2},
                {"series_id": "444", "title": "小说", "content_type": 1001, "episode_cnt": 20},
                {"series_id": "555", "title": "不可播放", "content_type": 1004, "episode_cnt": 20, "disable_play": true},
                {"series_id": 333, "title": "重复曲目", "content_type": 1007}
            ]}
        ]});
        let rows = parse_related(&root, "111").unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(
            (&*rows[0].series.id, &*rows[0].season, rows[0].upcoming),
            ("222", "第2季", false)
        );
        assert_eq!((&*rows[1].series.id, rows[1].upcoming), ("333", true));
    }

    #[test]
    fn pending_reservations_require_no_playable_id_and_empty_is_explicit() {
        let flat = json!({"data": {"subscribe_items": [
            {"item_id": 333, "name": "待播剧", "expected_rec_text": "预计下周", "schedule_publish_time": "1785000000"},
            {"item_id": 333, "name": "重复待播剧"}
        ]}});
        let rows = parse_reservations(&flat, false).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].series.id, "reservation:333");
        assert!(rows[0].matches("333"));
        assert_eq!(rows[0].scheduled_at, 1_785_000_000_000);
        assert!(parse_reservations(&flat, true).is_err());
        assert!(
            parse_reservations(&json!({"data":{"subscribe_items":null}}), true)
                .unwrap()
                .is_empty()
        );
        assert!(parse_reservations(&json!({"data":{}}), false).is_err());
        let nested = json!({"data": {"subscribe_items": [
            {"subscribe_data": {"series_id": "123456", "title": "已播剧", "episode_cnt": 5}, "is_online": true}
        ]}});
        let rows = parse_reservations(&nested, true).unwrap();
        assert_eq!(rows[0].series.id, "123456");
        assert_eq!(rows[0].series.badge, "全 5 集");
    }

    #[tokio::test]
    async fn timed_cursor_rejects_other_episodes_and_seek_positions() {
        let social = Social::new(Arc::new(RegisteredSource::new().unwrap())).unwrap();
        let cursor = DanmakuCursor {
            series: "101".into(),
            episode: "201".into(),
            start: 30_000,
            duration: 90_000,
            upstream_cursor: String::new(),
            device: Arc::new(Device {
                registration_epoch: hongguo_provider::contract::REGISTRATION_EPOCH,
                device_id: "123".into(),
                install_id: "456".into(),
                cdid: "fixture".into(),
                cookie: None,
            }),
        };
        assert!(cursor.matches_position("101", "201", 30_000, 90_000));
        for (series, episode, start, duration) in [
            ("102", "201", 30_000, 90_000),
            ("101", "202", 30_000, 90_000),
            ("101", "201", 20_000, 90_000),
            ("101", "201", 30_000, 92_000),
        ] {
            let failure = social
                .danmaku(series, episode, start, duration, Some(&cursor))
                .await
                .err()
                .unwrap();
            assert_eq!(failure.to_string(), "弹幕续页与当前播放位置不匹配");
        }
    }
}
