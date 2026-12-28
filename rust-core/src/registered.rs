// SPDX-License-Identifier: GPL-3.0-only
//! Anonymous registered playback, ported from main's DeviceRegister,
//! PlaybackDeviceSession, MobilePlayback/v5 and singleVideoModel/PlayerSignature.
//! Keep one instance per application. Account cookies never enter this client.
#[cfg(test)]
use crate::crypto;
use crate::{
    model::ModelError,
    provider::{MAX_REQUESTS, Provider, ProviderStore, Reply},
    source::{Ladder, ResponseReadError, read_response_limited, valid_id},
};
use anyhow::Context;
use hongguo_provider::contract::{RegistrationDecision, RegistrationInput, RegistrationInvocation};
#[cfg(test)]
use hongguo_provider::protocol::{ALTERNATE_PRELOAD, MODEL, PRELOAD, TAB};
#[cfg(test)]
use hongguo_provider::registration::REGISTER;
use hongguo_provider::{
    contract::{Decision, Failure, Identity, Invocation, NetworkRequest, ResolveInput},
    protocol::UA,
    registration::register as built_in_registration,
    resolver::resolve_from,
};
use rand::RngCore;
#[cfg(test)]
use reqwest::Url;
use reqwest::{
    Client,
    header::{HeaderMap, HeaderValue, SET_COOKIE},
    redirect,
};
#[cfg(test)]
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    fmt,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{sync::Mutex, time::Instant};
use uuid::Uuid;

mod profile;
pub use profile::DeviceProfileStore;
use profile::ProfileStorage;

const LIMIT: usize = 2 * 1024 * 1024;

/// Failures while obtaining a registered playback model, before opening the media.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[non_exhaustive]
pub enum PlaybackError {
    InvalidEpisode,
    Timeout,
    Network,
    HttpStatus(u16),
    RetryLater,
    EmptyResponse,
    ResponseTooLarge,
    DeviceUnavailable,
    InvalidDeviceResponse,
    ProviderFailed,
    Preparation,
    Model(ModelError),
}

impl fmt::Display for PlaybackError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidEpisode => f.write_str("分集编号无效"),
            Self::Timeout => f.write_str("注册源取流超时，请稍后重试"),
            Self::Network => f.write_str("连接注册源失败，请检查网络后重试"),
            Self::HttpStatus(status) => write!(f, "注册源请求失败（HTTP {status}）"),
            Self::RetryLater => f.write_str("注册源要求稍后重试"),
            Self::EmptyResponse => f.write_str("注册源返回空响应，请稍后重试"),
            Self::ResponseTooLarge => f.write_str("注册源响应超过大小限制"),
            Self::DeviceUnavailable => f.write_str("播放设备注册暂不可用，请稍后重试"),
            Self::InvalidDeviceResponse => f.write_str("播放设备注册响应无效"),
            Self::ProviderFailed => f.write_str("取流插件执行失败，重试时将使用备用版本"),
            Self::Preparation => f.write_str("无法准备注册源请求"),
            Self::Model(error) => error.fmt(f),
        }
    }
}

impl std::error::Error for PlaybackError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Model(error) => Some(error),
            _ => None,
        }
    }
}

impl From<ModelError> for PlaybackError {
    fn from(error: ModelError) -> Self {
        Self::Model(error)
    }
}

impl From<Failure> for PlaybackError {
    fn from(error: Failure) -> Self {
        match error {
            Failure::Empty => Self::EmptyResponse,
            Failure::RetryLater => Self::RetryLater,
            Failure::Http(status) => Self::HttpStatus(status),
            Failure::ResponseTooLarge => Self::ResponseTooLarge,
            Failure::Model(error) => Self::Model(error),
            Failure::Preparation => Self::Preparation,
        }
    }
}

impl PlaybackError {
    fn from_request(error: reqwest::Error) -> Self {
        if error.is_timeout() {
            Self::Timeout
        } else {
            Self::Network
        }
    }
}

#[derive(Clone, PartialEq, Eq)]
pub(crate) struct Device {
    pub(crate) device_id: String,
    pub(crate) install_id: String,
    pub(crate) cdid: String,
    pub(crate) cookie: Option<HeaderValue>,
    pub(crate) registration_epoch: u64,
}
impl From<&Device> for Identity {
    fn from(device: &Device) -> Self {
        Self {
            device_id: device.device_id.clone(),
            install_id: device.install_id.clone(),
            cdid: device.cdid.clone(),
        }
    }
}

#[derive(Default)]
struct Session {
    device: Option<Arc<Device>>,
    empty_rounds: u8,
    retry_after: Option<Instant>,
    storage: ProfileStorage,
}

/// Registers lazily on foreground playback; concurrent requests share the identity.
/// Transient empty responses can replace an identity on a later request, at most
/// once per 30 seconds. HTTP/business rejection and Retry-After never rotate it.
pub struct RegisteredSource {
    client: Client,
    session: Mutex<Session>,
    #[cfg(test)]
    register_url: Url,
    #[cfg(test)]
    model_url: Url,
    #[cfg(test)]
    tab_url: Url,
    #[cfg(test)]
    mobile_url: Option<Url>,
    #[cfg(test)]
    alternate_mobile_url: Url,
    signer_seed: [u8; 18],
    started_ms: u64,
    providers: Option<Arc<ProviderStore>>,
}
impl RegisteredSource {
    pub fn new() -> anyhow::Result<Self> {
        let client = Client::builder()
            .https_only(true)
            .redirect(redirect::Policy::none())
            .connect_timeout(Duration::from_secs(4))
            .read_timeout(Duration::from_secs(4))
            .timeout(Duration::from_secs(8))
            .user_agent(UA)
            .build()
            .context("无法初始化注册源连接")?;
        let mut signer_seed = [0; 18];
        rand::rngs::OsRng.fill_bytes(&mut signer_seed);
        Ok(Self {
            client,
            session: Mutex::new(Session::default()),
            #[cfg(test)]
            register_url: Url::parse(REGISTER)?,
            #[cfg(test)]
            model_url: Url::parse(MODEL)?,
            #[cfg(test)]
            tab_url: Url::parse(TAB)?,
            #[cfg(test)]
            mobile_url: Some(Url::parse(PRELOAD)?),
            #[cfg(test)]
            alternate_mobile_url: Url::parse(ALTERNATE_PRELOAD)?,
            signer_seed,
            started_ms: now_ms(),
            providers: None,
        })
    }

    /// Enables lazy restore and best-effort persistence of the anonymous device.
    /// Build one source per application so the identity and writes are shared.
    pub fn with_profile_store(mut self, store: impl DeviceProfileStore + 'static) -> Self {
        self.session.get_mut().storage = ProfileStorage::Unread(Arc::new(store));
        self
    }

    pub fn with_provider_store(mut self, store: Arc<ProviderStore>) -> Self {
        self.providers = Some(store);
        self
    }

    pub async fn ladder(&self, episode: &str) -> Result<Ladder, PlaybackError> {
        if !valid_id(episode) {
            return Err(PlaybackError::InvalidEpisode);
        }
        tokio::time::timeout(Duration::from_secs(12), self.resolve(episode))
            .await
            .map_err(|_| PlaybackError::Timeout)?
    }
    pub(crate) async fn identity(&self) -> Result<Arc<Device>, PlaybackError> {
        let mut state = self.session.lock().await;
        if state.device.is_none()
            && let Some(device) = state.storage.restore().await
        {
            state.device = Some(device);
        }
        let registration_epoch = self.registration_epoch();
        let cooling = state.retry_after.is_some_and(|at| Instant::now() < at);
        if let Some(device) = &state.device {
            if (device.registration_epoch == registration_epoch && state.empty_rounds < 2)
                || cooling
            {
                return Ok(device.clone());
            }
        } else if cooling {
            return Err(PlaybackError::DeviceUnavailable);
        }
        // Set before await so cancellation cannot create an unbounded registration loop.
        state.retry_after = Some(Instant::now() + Duration::from_secs(30));
        let fresh = Arc::new(self.register().await?);
        state.device = Some(fresh.clone());
        state.empty_rounds = 0;
        state.storage.save(&fresh);
        Ok(fresh)
    }
    pub async fn prepare_registration(&self) -> Result<(), PlaybackError> {
        tokio::time::timeout(Duration::from_secs(12), self.identity())
            .await
            .map_err(|_| PlaybackError::Timeout)?
            .map(|_| ())
    }

    pub fn registration_epoch(&self) -> u64 {
        self.providers
            .as_ref()
            .and_then(|store| store.active())
            .map_or(hongguo_provider::contract::REGISTRATION_EPOCH, |p| {
                p.registration_epoch()
            })
    }

    pub fn provider_revision(&self) -> Option<u64> {
        self.providers.as_ref()?.active().map(|p| p.revision())
    }

    async fn register(&self) -> Result<Device, PlaybackError> {
        let provider = self.providers.as_ref().and_then(|store| store.active());
        match self.run_registration(provider.as_ref()).await {
            Err(ResolveError::Provider { sent }) => {
                if let (Some(store), Some(provider)) = (&self.providers, &provider) {
                    store.reject(provider);
                }
                if sent {
                    return Err(PlaybackError::ProviderFailed);
                }
                self.run_registration(None)
                    .await
                    .map_err(|error| match error {
                        ResolveError::Provider { .. } => PlaybackError::Preparation,
                        ResolveError::Upstream(error) => error,
                    })
            }
            Err(ResolveError::Upstream(error)) => Err(error),
            Ok(device) => Ok(device),
        }
    }

    async fn run_registration(
        &self,
        provider: Option<&Arc<Provider>>,
    ) -> Result<Device, ResolveError> {
        let mut response = None;
        let mut cookie = None;
        for sent in 0..=MAX_REQUESTS {
            let input = RegistrationInput {
                context: BTreeMap::new(),
                response,
            };
            let decision = if let Some(provider) = provider {
                let runner = provider.clone();
                tokio::task::spawn_blocking(move || runner.register(input))
                    .await
                    .ok()
                    .and_then(Result::ok)
                    .ok_or(ResolveError::Provider { sent: sent > 0 })?
            } else {
                let mut entropy = [0; 32];
                rand::rngs::OsRng.fill_bytes(&mut entropy);
                built_in_registration(&RegistrationInvocation {
                    input,
                    now_ms: now_ms(),
                    entropy,
                })
            };
            match decision {
                RegistrationDecision::Ready {
                    device_id,
                    install_id,
                } => {
                    return Ok(Device {
                        device_id,
                        install_id,
                        cdid: Uuid::new_v4().to_string(),
                        registration_epoch: provider
                            .map_or(hongguo_provider::contract::REGISTRATION_EPOCH, |p| {
                                p.registration_epoch()
                            }),
                        cookie,
                    });
                }
                RegistrationDecision::Failed { error } => {
                    return Err(ResolveError::Upstream(match error {
                        Failure::Model(ModelError::InvalidResponse) => {
                            PlaybackError::InvalidDeviceResponse
                        }
                        error => error.into(),
                    }));
                }
                RegistrationDecision::Request { request } if sent < MAX_REQUESTS => {
                    let url = request.url;
                    #[cfg(test)]
                    let url = {
                        let _ = url;
                        self.register_url.clone()
                    };
                    let mut call = self.client.post(url).body(request.body.unwrap_or_default());
                    for (key, value) in request.headers {
                        call = call.header(key, value);
                    }
                    let reply = call
                        .send()
                        .await
                        .map_err(|e| ResolveError::Upstream(PlaybackError::from_request(e)))?;
                    cookie = registration_cookie(reply.headers()).or(cookie);
                    let bytes = response_bytes(reply)
                        .await
                        .map_err(ResolveError::Upstream)?;
                    response = Some(Reply {
                        continuation: request.continuation,
                        status: 200,
                        retry_after: false,
                        body: bytes,
                    });
                }
                RegistrationDecision::Request { .. } => {
                    return Err(ResolveError::Provider { sent: true });
                }
            }
        }
        unreachable!()
    }
    async fn resolve(&self, episode: &str) -> Result<Ladder, PlaybackError> {
        let device = self.identity().await?;
        let result = self.resolve_ladder(episode, &device).await;
        let mut state = self.session.lock().await;
        if state
            .device
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(current, &device))
        {
            match &result {
                Ok(_) => state.empty_rounds = 0,
                Err(PlaybackError::EmptyResponse) => {
                    state.empty_rounds = state.empty_rounds.saturating_add(1)
                }
                _ => state.empty_rounds = 0,
            }
        }
        result
    }

    async fn resolve_ladder(
        &self,
        episode: &str,
        device: &Device,
    ) -> Result<Ladder, PlaybackError> {
        if let Some(store) = &self.providers {
            let loader = store.clone();
            if let Ok(Some(provider)) = tokio::task::spawn_blocking(move || loader.active()).await {
                match self.run_provider(episode, device, Some(&provider)).await {
                    Ok(ladder) => {
                        let store = store.clone();
                        let _ = tokio::task::spawn_blocking(move || store.mark_resolved(&provider))
                            .await;
                        return Ok(ladder);
                    }
                    Err(ResolveError::Upstream(error)) => return Err(error),
                    Err(ResolveError::Provider { sent }) => {
                        let store = store.clone();
                        let _ = tokio::task::spawn_blocking(move || store.reject(&provider)).await;
                        // Retrying a failed module after it sent a request would repeat upstream work.
                        if sent {
                            return Err(PlaybackError::ProviderFailed);
                        }
                    }
                }
            }
        }
        self.run_provider(episode, device, None)
            .await
            .map_err(|error| match error {
                ResolveError::Upstream(error) => error,
                ResolveError::Provider { .. } => PlaybackError::Preparation,
            })
    }

    async fn run_provider(
        &self,
        episode: &str,
        device: &Device,
        provider: Option<&Arc<Provider>>,
    ) -> Result<Ladder, ResolveError> {
        let mut response = None;
        for index in 0..=MAX_REQUESTS {
            let input = ResolveInput {
                episode: episode.to_owned(),
                identity: device.into(),
                primary_only: false,
                response,
            };
            let decision = if let Some(provider) = provider {
                let runner = provider.clone();
                let Ok(Ok(decision)) =
                    tokio::task::spawn_blocking(move || runner.step(input)).await
                else {
                    return Err(ResolveError::Provider { sent: index > 0 });
                };
                decision
            } else {
                let mut entropy = [0; 24];
                rand::rngs::OsRng.fill_bytes(&mut entropy);
                #[cfg(test)]
                let mobile = self.mobile_url.is_some();
                #[cfg(not(test))]
                let mobile = true;
                resolve_from(
                    &Invocation {
                        input,
                        now_ms: now_ms(),
                        started_ms: self.started_ms,
                        signer_seed: self.signer_seed,
                        entropy,
                    },
                    mobile,
                )
            };
            match decision {
                Decision::Ready { variants, .. } => return Ok(Ladder::registered(variants)),
                Decision::Failed { error } => return Err(ResolveError::Upstream(error.into())),
                Decision::Request { request } if index < MAX_REQUESTS => {
                    response = Some(
                        self.execute_provider_request(request)
                            .await
                            .map_err(ResolveError::Upstream)?,
                    );
                }
                Decision::Request { .. } => return Err(ResolveError::Provider { sent: true }),
            }
        }
        unreachable!("each provider loop either resolves or reaches the request limit")
    }

    async fn execute_provider_request(
        &self,
        request: NetworkRequest,
    ) -> Result<Reply, PlaybackError> {
        #[cfg(test)]
        let request = self.fixture_request(request);
        let mut call = match request.body {
            Some(body) => self.client.post(request.url).body(body),
            None => self.client.get(request.url),
        };
        for (name, value) in request.headers {
            call = call.header(name, value);
        }
        let response = call.send().await.map_err(PlaybackError::from_request)?;
        let status = response.status().as_u16();
        if !response.status().is_success() {
            return Err(PlaybackError::HttpStatus(status));
        }
        if response.headers().contains_key("retry-after") {
            return Err(PlaybackError::RetryLater);
        }
        let body = read_response_limited(response, LIMIT)
            .await
            .map_err(read_error)?;
        Ok(Reply {
            continuation: request.continuation,
            status,
            retry_after: false,
            body,
        })
    }

    #[cfg(test)]
    fn fixture_request(&self, mut request: NetworkRequest) -> NetworkRequest {
        let endpoint = &request.url[..url::Position::AfterPath];
        let fixture = if endpoint == PRELOAD {
            self.mobile_url.as_ref()
        } else if endpoint == TAB {
            Some(&self.tab_url)
        } else if endpoint == MODEL && !request.headers.contains_key("content-encoding") {
            Some(&self.model_url)
        } else if endpoint == ALTERNATE_PRELOAD {
            Some(&self.alternate_mobile_url)
        } else {
            None
        };
        if let Some(fixture) = fixture {
            let mut url = fixture.clone();
            url.set_query(request.url.query());
            request.url = url;
        }
        request
    }
}

enum ResolveError {
    Upstream(PlaybackError),
    Provider { sent: bool },
}

async fn response_bytes(response: reqwest::Response) -> Result<Vec<u8>, PlaybackError> {
    if !response.status().is_success() {
        return Err(PlaybackError::HttpStatus(response.status().as_u16()));
    }
    if response.headers().contains_key("retry-after") {
        return Err(PlaybackError::RetryLater);
    }
    let bytes = read_response_limited(response, LIMIT)
        .await
        .map_err(read_error)?;
    if bytes.iter().all(u8::is_ascii_whitespace) {
        return Err(PlaybackError::EmptyResponse);
    }
    Ok(bytes)
}
fn read_error(error: ResponseReadError) -> PlaybackError {
    match error {
        ResponseReadError::TooLarge => PlaybackError::ResponseTooLarge,
        ResponseReadError::Timeout => PlaybackError::Timeout,
        ResponseReadError::Network => PlaybackError::Network,
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
#[cfg(test)]
fn parse_device(value: &Value) -> Result<Device, PlaybackError> {
    let (device_id, install_id) = hongguo_provider::registration::parse_device(value)
        .map_err(|_| PlaybackError::InvalidDeviceResponse)?;
    Ok(Device {
        device_id,
        install_id,
        cdid: Uuid::new_v4().to_string(),
        cookie: None,
        registration_epoch: hongguo_provider::contract::REGISTRATION_EPOCH,
    })
}

fn valid_device_id(value: &str) -> bool {
    valid_id(value) && value.bytes().any(|b| b != b'0')
}

fn is_anonymous_cookie(name: &str) -> bool {
    matches!(
        name,
        "install_id" | "ttreq" | "store-region" | "store-region-src"
    )
}

fn registration_cookie(headers: &HeaderMap) -> Option<HeaderValue> {
    let mut cookies = BTreeMap::new();
    for header in headers.get_all(SET_COOKIE) {
        if let Ok(value) = header.to_str()
            && let Some((name, value)) = value
                .split(';')
                .next()
                .and_then(|part| part.split_once('='))
            && is_anonymous_cookie(name)
        {
            cookies.insert(name, value);
        }
    }
    let value = cookies
        .into_iter()
        .map(|(name, value)| format!("{name}={value}"))
        .collect::<Vec<_>>()
        .join("; ");
    (!value.is_empty())
        .then(|| {
            let mut cookie = HeaderValue::from_str(&value).ok()?;
            cookie.set_sensitive(true);
            Some(cookie)
        })
        .flatten()
}

#[cfg(test)]
fn registration_payload(now: u64) -> Value {
    let mut entropy = [0; 32];
    rand::rngs::OsRng.fill_bytes(&mut entropy);
    hongguo_provider::registration::payload(&RegistrationInvocation {
        input: RegistrationInput::default(),
        now_ms: now,
        entropy,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    const GOOD: &str = r#"{"code":0,"data":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h264","vwidth":720,"vheight":1280}]}}}"#;

    #[derive(Clone, Default)]
    struct MemoryProfileStore {
        bytes: Arc<std::sync::Mutex<Option<Vec<u8>>>>,
        saved: Arc<tokio::sync::Notify>,
    }

    impl DeviceProfileStore for MemoryProfileStore {
        fn load(&self) -> anyhow::Result<Option<Vec<u8>>> {
            Ok(self.bytes.lock().unwrap().clone())
        }

        fn save(&self, profile: &[u8]) -> anyhow::Result<()> {
            *self.bytes.lock().unwrap() = Some(profile.to_vec());
            self.saved.notify_one();
            Ok(())
        }
    }

    struct Fixture {
        source: Arc<RegisteredSource>,
        registers: Arc<AtomicUsize>,
        models: Arc<AtomicUsize>,
        task: tokio::task::JoinHandle<()>,
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            self.task.abort();
        }
    }
    async fn fixture(
        register: &'static str,
        status: u16,
        body: &'static str,
        backoff: bool,
        tab_body: &'static str,
        store: Option<MemoryProfileStore>,
    ) -> Fixture {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = Url::parse(&format!("http://{}", listener.local_addr().unwrap())).unwrap();
        let registers = Arc::new(AtomicUsize::new(0));
        let models = Arc::new(AtomicUsize::new(0));
        let (r, m) = (registers.clone(), models.clone());
        let task = tokio::spawn(async move {
            loop {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut request = Vec::new();
                let mut b = [0];
                while !request.ends_with(b"\r\n\r\n") {
                    socket.read_exact(&mut b).await.unwrap();
                    request.push(b[0]);
                    assert!(request.len() < 16000);
                }
                let raw_headers = String::from_utf8(request).unwrap();
                let headers = raw_headers.to_ascii_lowercase();
                let length: usize = headers
                    .lines()
                    .find_map(|s| s.strip_prefix("content-length: "))
                    .unwrap_or("0")
                    .parse()
                    .unwrap();
                let mut payload = vec![0; length];
                socket.read_exact(&mut payload).await.unwrap();
                assert!(
                    !headers.contains("\r\ncookie:") && !headers.contains("\r\nauthorization:")
                );
                let is_register = headers.starts_with("post /register ");
                let (code, response) = if is_register {
                    r.fetch_add(1, Ordering::SeqCst);
                    assert!(payload.starts_with(&crypto::hex("746305100000")));
                    assert!(!headers.contains("x-argus") && !headers.contains("x-gorgon"));
                    assert!(headers.contains(&format!(
                        "x-ss-stub: {}",
                        crypto::hex_string(&crypto::md5(&payload))
                    )));
                    (200, register)
                } else if headers.starts_with("post /mobile?")
                    || headers.starts_with("post /alternate?")
                {
                    use std::io::Read;
                    m.fetch_add(1, Ordering::SeqCst);
                    assert!(
                        headers.contains("device_id=333")
                            && headers.contains("iid=444")
                            && headers.contains("version_code=74732")
                    );
                    assert!(
                        headers.contains("x-medusa:")
                            && headers.contains("x-helios:")
                            && !headers.contains("x-argus:")
                            && !headers.contains("x-gorgon:")
                    );
                    assert!(headers.contains(&format!(
                        "x-ss-stub: {}",
                        crypto::hex_string(&crypto::md5(&payload))
                    )));
                    let mut decoded = Vec::new();
                    flate2::read::GzDecoder::new(payload.as_slice())
                        .read_to_end(&mut decoded)
                        .unwrap();
                    let payload: Value = serde_json::from_slice(&decoded).unwrap();
                    assert_eq!(payload["video_id"], "123");
                    assert_eq!(payload["device_level"], 4);
                    assert_eq!(payload["source"], 4);
                    assert!(payload.get("mixed_video_id_map").is_none());
                    if headers.starts_with("post /alternate?") {
                        (
                            200,
                            r#"{"code":0,"data":{"1004":{"123":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h265"}]}}}}}"#,
                        )
                    } else {
                        (status, body)
                    }
                } else if headers.starts_with("get /tab?") {
                    m.fetch_add(1, Ordering::SeqCst);
                    assert!(payload.is_empty());
                    assert!(headers.contains("x-medusa:") && headers.contains("x-helios:"));
                    for header in ["x-ss-stub:", "content-type:", "content-encoding:"] {
                        assert!(!headers.contains(header));
                    }
                    let path = raw_headers
                        .lines()
                        .next()
                        .unwrap()
                        .split_whitespace()
                        .nth(1)
                        .unwrap();
                    let query: BTreeMap<_, _> = Url::parse("https://example.invalid")
                        .unwrap()
                        .join(path)
                        .unwrap()
                        .query_pairs()
                        .into_owned()
                        .collect();
                    for (key, value) in [
                        ("video_id", "123"),
                        ("video_id_type", "0"),
                        ("device_level", "1"),
                        ("need_all_video_definition", "1"),
                        ("video_platform", "1024"),
                        ("use_os_player", "0"),
                        ("need_mp4_align", "0"),
                        ("source", "0"),
                        ("from_video_id", ""),
                        ("version_code", "74732"),
                        ("device_id", "333"),
                        ("iid", "444"),
                    ] {
                        assert_eq!(query.get(key).map(String::as_str), Some(value));
                    }
                    assert!(Uuid::parse_str(&query["cdid"]).is_ok());
                    (200, tab_body)
                } else {
                    m.fetch_add(1, Ordering::SeqCst);
                    assert!(headers.starts_with("post /model?"));
                    assert!(
                        headers.contains("device_id=333")
                            && headers.contains("iid=444")
                            && headers.contains("version_code=73532")
                    );
                    let query = raw_headers
                        .lines()
                        .next()
                        .unwrap()
                        .split_whitespace()
                        .nth(1)
                        .unwrap()
                        .split_once('?')
                        .unwrap()
                        .1;
                    let ticket = headers
                        .lines()
                        .find_map(|s| s.strip_prefix("x-ss-req-ticket: "))
                        .unwrap()
                        .parse()
                        .unwrap();
                    // Query values here are ASCII; recompute the signature over exact request bytes.
                    let expected = crypto::headers(query, Some(&payload), "333", ticket, &[0; 11]);
                    assert!(headers.contains(&format!("x-gorgon: {}", expected["x-gorgon"])));
                    assert!(headers.contains("x-argus:") && headers.contains("x-ladon:"));
                    let payload: Value = serde_json::from_slice(&payload).unwrap();
                    assert_eq!(payload["video_id"], "123");
                    (status, body)
                };
                let retry = if !is_register && backoff {
                    "Retry-After: 60\r\n"
                } else {
                    ""
                };
                let cookies = if is_register {
                    "Set-Cookie: ttreq=guest-fixture; Path=/\r\nSet-Cookie: sessionid=private-fixture; HttpOnly\r\n"
                } else {
                    ""
                };
                let response = format!(
                    "HTTP/1.1 {code} Fixture\r\nContent-Length: {}\r\n{retry}{cookies}Connection: close\r\n\r\n{response}",
                    response.len()
                );
                socket.write_all(response.as_bytes()).await.unwrap();
            }
        });
        let source = RegisteredSource {
            client: Client::builder().no_proxy().build().unwrap(),
            session: Mutex::new(Session::default()),
            register_url: base.join("register").unwrap(),
            model_url: base.join("model").unwrap(),
            tab_url: base.join("tab").unwrap(),
            mobile_url: None,
            alternate_mobile_url: base.join("alternate").unwrap(),
            signer_seed: [0; 18],
            started_ms: now_ms(),
            providers: None,
        };
        let source = match store {
            Some(store) => source.with_profile_store(store),
            None => source,
        };
        Fixture {
            source: Arc::new(source),
            registers,
            models,
            task,
        }
    }
    #[tokio::test]
    async fn mobile_primary_binds_gzip_and_empty_response_uses_v5_tab() {
        use PlaybackError as Error;

        for (status, body, backoff, calls, failure, tab_body) in [
            (
                200,
                r#"{"code":0,"data":{"video_id":"123","video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h264"}]}}}"#,
                false,
                1,
                None,
                "",
            ),
            (
                200,
                r#"{"code":0,"data":{"video_id":"999","video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4"}]}}}"#,
                false,
                1,
                Some(ModelError::EpisodeMissing.into()),
                "",
            ),
            (
                200,
                r#"{"code":0,"data":{"1004":{"123":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h264"}]}}}}}"#,
                false,
                1,
                None,
                "",
            ),
            (403, "", false, 1, Some(Error::HttpStatus(403)), ""),
            (429, "", false, 1, Some(Error::HttpStatus(429)), ""),
            (
                200,
                r#"{"code":110001}"#,
                false,
                1,
                Some(ModelError::Rejected(110001).into()),
                "",
            ),
            (200, "", true, 1, Some(Error::RetryLater), ""),
            (200, " \n\t", false, 2, Some(Error::EmptyResponse), ""),
            (
                200,
                "{",
                false,
                1,
                Some(ModelError::InvalidResponse.into()),
                "",
            ),
            (
                200,
                r#"{"code":0,"data":{"1004":{"123":{"video_model":{"video_list":[]}}}}}"#,
                false,
                2,
                Some(ModelError::NoPlayableSource.into()),
                "",
            ),
            (
                200,
                "",
                false,
                2,
                None,
                r#"{"code":0,"data":{"video_model_data":{"123":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h264"}]}}}}}"#,
            ),
            (
                200,
                "",
                false,
                3,
                None,
                r#"{"code":0,"data":{"video_model_data":{"123":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"bytevc2"}]}}}}}"#,
            ),
            (
                200,
                "",
                false,
                2,
                Some(ModelError::EpisodeMissing.into()),
                r#"{"code":0,"data":{"video_model_data":{"999":{"video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4"}]}}}}}"#,
            ),
        ] {
            let mut f = fixture(
                r#"{"device_id":333,"install_id":444}"#,
                status,
                body,
                backoff,
                tab_body,
                None,
            )
            .await;
            let source = Arc::get_mut(&mut f.source).unwrap();
            source.mobile_url = Some(source.model_url.join("mobile").unwrap());
            assert_eq!(f.source.ladder("123").await.err(), failure);
            assert_eq!(f.models.load(Ordering::SeqCst), calls);
            assert_eq!(f.registers.load(Ordering::SeqCst), 1);
        }
    }
    #[tokio::test]
    async fn concurrent_playback_registers_once_and_reuses_signed_identity() {
        let f = fixture(
            r#"{"device_id":333,"install_id_str":"444"}"#,
            200,
            GOOD,
            false,
            "",
            None,
        )
        .await;
        let (a, b, c) = tokio::join!(
            f.source.ladder("123"),
            f.source.ladder("123"),
            f.source.ladder("123")
        );
        for result in [a, b, c] {
            assert_eq!(result.unwrap().select(1080, None).unwrap().quality, 720);
        }
        assert_eq!(f.registers.load(Ordering::SeqCst), 1);
        assert_eq!(f.models.load(Ordering::SeqCst), 3);
    }
    #[tokio::test]
    async fn rejection_backoff_and_missing_episode_never_rotate_or_fall_through() {
        for (status, body, backoff) in [
            (403, "", false),
            (429, "", false),
            (200, r#"{"code":110001}"#, false),
            (200, "", true),
            (
                200,
                r#"{"code":0,"data":{"999":{"video_model":{}}}}"#,
                false,
            ),
        ] {
            let f = fixture(
                r#"{"device_id":"333","install_id":444}"#,
                status,
                body,
                backoff,
                "",
                None,
            )
            .await;
            for _ in 0..3 {
                assert!(f.source.ladder("123").await.is_err());
            }
            assert_eq!(f.registers.load(Ordering::SeqCst), 1);
            assert_eq!(f.models.load(Ordering::SeqCst), 3);
            assert_eq!(f.source.session.lock().await.empty_rounds, 0);
        }
    }
    #[tokio::test]
    async fn invalid_registration_is_not_saved_and_is_cooled_down() {
        let store = MemoryProfileStore::default();
        let f = fixture(
            r#"{"device_id":"000","install_id":444}"#,
            200,
            GOOD,
            false,
            "",
            Some(store.clone()),
        )
        .await;
        assert_eq!(
            f.source.ladder("bad").await.err(),
            Some(PlaybackError::InvalidEpisode)
        );
        assert_eq!(f.registers.load(Ordering::SeqCst), 0);
        assert_eq!(
            f.source.ladder("123").await.err(),
            Some(PlaybackError::InvalidDeviceResponse)
        );
        for _ in 0..2 {
            assert_eq!(
                f.source.ladder("123").await.err(),
                Some(PlaybackError::DeviceUnavailable)
            );
        }
        assert!(f.source.session.lock().await.device.is_none());
        assert!(store.load().unwrap().is_none());
        assert_eq!(f.registers.load(Ordering::SeqCst), 1);
        assert_eq!(f.models.load(Ordering::SeqCst), 0);
    }
    #[tokio::test]
    async fn distinguishes_an_oversized_response_from_a_stalled_body() {
        use tokio::io::{AsyncBufReadExt, BufReader};

        for (length, error) in [
            (LIMIT + 1, PlaybackError::ResponseTooLarge),
            (4, PlaybackError::Timeout),
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let url = format!("http://{}", listener.local_addr().unwrap());
            let server = tokio::spawn(async move {
                let (socket, _) = listener.accept().await.unwrap();
                let mut request = BufReader::new(socket);
                let mut line = String::new();
                loop {
                    assert_ne!(request.read_line(&mut line).await.unwrap(), 0);
                    if line == "\r\n" {
                        break;
                    }
                    line.clear();
                }
                let headers = format!("HTTP/1.1 200 OK\r\nContent-Length: {length}\r\n\r\n");
                request
                    .get_mut()
                    .write_all(headers.as_bytes())
                    .await
                    .unwrap();
                std::future::pending::<()>().await;
            });
            let client = Client::builder()
                .no_proxy()
                .read_timeout(Duration::from_millis(500))
                .build()
                .unwrap();
            let response = client.get(url).send().await.unwrap();
            let result = response_bytes(response).await;
            server.abort();
            assert_eq!(result, Err(error));
        }
    }
    #[tokio::test]
    async fn reopens_anonymous_profile_without_registering_again() {
        let store = MemoryProfileStore::default();
        let cold = fixture(
            r#"{"device_id":333,"install_id":444}"#,
            200,
            GOOD,
            false,
            "",
            Some(store.clone()),
        )
        .await;
        assert!(cold.source.ladder("123").await.is_ok());
        let original = cold.source.identity().await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), store.saved.notified())
            .await
            .unwrap();
        let saved = String::from_utf8(store.load().unwrap().unwrap()).unwrap();
        assert!(saved.contains("ttreq=guest-fixture") && !saved.contains("private-fixture"));
        drop(cold);

        let reopened = fixture("", 200, GOOD, false, "", Some(store)).await;
        assert_eq!(reopened.registers.load(Ordering::SeqCst), 0);
        assert!(reopened.source.ladder("123").await.is_ok());
        let restored = reopened.source.identity().await.unwrap();
        assert!(restored.as_ref() == original.as_ref());
        assert!(restored.cookie.as_ref().unwrap().is_sensitive());
        assert_eq!(reopened.registers.load(Ordering::SeqCst), 0);
    }

    #[tokio::test]
    async fn leaves_invalid_stored_profile_intact_and_uses_memory() {
        for (version, cookie) in [(2, "ttreq=fixture"), (1, "sessionid=private-fixture")] {
            let store = MemoryProfileStore::default();
            let saved = serde_json::to_vec(&json!({
                "version": version, "device_id": "333", "install_id": "444",
                "cdid": Uuid::new_v4().to_string(), "cookie": cookie,
            }))
            .unwrap();
            store.save(&saved).unwrap();
            let f = fixture(
                r#"{"device_id":333,"install_id":444}"#,
                200,
                GOOD,
                false,
                "",
                Some(store.clone()),
            )
            .await;
            assert!(f.source.ladder("123").await.is_ok());
            assert_eq!(f.registers.load(Ordering::SeqCst), 1);
            assert!(matches!(
                f.source.session.lock().await.storage,
                ProfileStorage::Disabled
            ));
            assert_eq!(store.load().unwrap().unwrap(), saved);
        }
    }

    #[tokio::test]
    async fn persistent_empty_rotates_only_on_later_foreground_call_after_cooldown() {
        let f = fixture(
            r#"{"device_id":333,"install_id":444}"#,
            200,
            "",
            false,
            "",
            None,
        )
        .await;
        for _ in 0..3 {
            assert!(f.source.ladder("123").await.is_err());
        }
        assert_eq!(f.registers.load(Ordering::SeqCst), 1);
        f.source.session.lock().await.retry_after = Some(Instant::now() - Duration::from_secs(1));
        assert!(f.source.ladder("123").await.is_err());
        assert_eq!(f.registers.load(Ordering::SeqCst), 2);
        assert!(f.source.ladder("123").await.is_err());
        assert_eq!(f.registers.load(Ordering::SeqCst), 2);
    }
    #[test]
    fn registration_payload_preserves_protocol_types_and_has_no_fixed_identity() {
        let p = registration_payload(123);
        assert_eq!(p["header"]["os_version"], "16");
        assert_eq!(p["header"]["aid"], 8662);
        assert!(p["header"].get("device_id").is_none());
        assert!(p["header"].get("install_id").is_none());
        for device in [
            json!({}),
            json!({"device_id":"bad","install_id":444}),
            json!({"device_id":-1,"install_id":444}),
        ] {
            assert!(parse_device(&device).is_err());
        }
    }
    #[tokio::test]
    #[ignore = "build rust-provider for wasm32-unknown-unknown first"]
    async fn compiled_wasm_drives_registration_and_model_through_production_transport() {
        use ed25519_dalek::{Signer, SigningKey};
        let mut fixture = fixture(r#"{"device_id":333,"install_id":444}"#, 200,
            r#"{"code":0,"data":{"video_id":"123","video_model":{"video_list":[{"main_url":"https://media.example/clip.mp4","codec_type":"h264"}]}}}"#,
            false, "", None).await;
        let root = tempfile::tempdir().unwrap();
        let key = SigningKey::from_bytes(&[63; 32]);
        let wasm =
            std::fs::read(std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(
                "../rust-provider/target/wasm32-unknown-unknown/release/hongguo_provider.wasm",
            ))
            .unwrap();
        let mut package = [
            b"HGPWASM1".as_slice(),
            &hongguo_provider::contract::ABI.to_le_bytes(),
            &1u64.to_le_bytes(),
            &wasm,
        ]
        .concat();
        package.extend_from_slice(&key.sign(&package).to_bytes());
        let store = Arc::new(ProviderStore::new(root.path(), key.verifying_key()));
        store.install(&package).unwrap();
        let source = Arc::get_mut(&mut fixture.source).unwrap();
        source.mobile_url = Some(source.register_url.join("mobile").unwrap());
        source.providers = Some(store.clone());
        let ladder = fixture.source.ladder("123").await.unwrap();
        assert!(ladder.select(1080, None).is_some());
        assert_eq!(fixture.registers.load(Ordering::SeqCst), 1);
        assert_eq!(fixture.models.load(Ordering::SeqCst), 1);
        assert_eq!(fixture.source.provider_revision(), Some(1));
        let device = fixture.source.identity().await.unwrap();
        assert_eq!(
            device.cookie.as_ref().unwrap().to_str().unwrap(),
            "ttreq=guest-fixture"
        );
    }
    fn epoch_package(epoch: u64, revision: u64, response: &str) -> Vec<u8> {
        use ed25519_dalek::{Signer, SigningKey};
        let data = response
            .bytes()
            .map(|b| format!("\\{b:02x}"))
            .collect::<String>();
        let result = (16u64 << 32) | response.len() as u64;
        let abi = hongguo_provider::contract::ABI;
        let wasm = wat::parse_str(format!(
            r#"(module
            (memory (export "memory") 1)
            (data (i32.const 16) "{data}")
            (func (export "provider_abi") (result i32) i32.const {abi})
            (func (export "provider_registration_epoch") (result i64) i64.const {epoch})
            (func (export "provider_alloc") (param i32) (result i32) i32.const 4096)
            (func (export "provider_step") (param i32 i32) (result i64) unreachable)
            (func (export "provider_register") (param i32 i32) (result i64) i64.const {result})
        )"#
        ))
        .unwrap();
        let mut package = [
            b"HGPWASM1".as_slice(),
            &abi.to_le_bytes(),
            &revision.to_le_bytes(),
            &wasm,
        ]
        .concat();
        package.extend_from_slice(&SigningKey::from_bytes(&[64; 32]).sign(&package).to_bytes());
        package
    }

    #[tokio::test]
    async fn epoch_update_refreshes_identity_but_model_update_reuses_and_persists_it() {
        let profile = MemoryProfileStore::default();
        let mut fixture = fixture(
            r#"{"device_id":333,"install_id":444}"#,
            200,
            GOOD,
            false,
            "",
            Some(profile.clone()),
        )
        .await;
        let root = tempfile::tempdir().unwrap();
        let store = Arc::new(ProviderStore::new(
            root.path(),
            ed25519_dalek::SigningKey::from_bytes(&[64; 32]).verifying_key(),
        ));
        Arc::get_mut(&mut fixture.source).unwrap().providers = Some(store.clone());
        let original = fixture.source.identity().await.unwrap();
        profile.saved.notified().await;
        fixture.source.session.lock().await.retry_after = None;
        let response = r#"{"action":"ready","device_id":"555","install_id":"666"}"#;
        store.install(&epoch_package(1, 1, response)).unwrap();
        assert!(Arc::ptr_eq(
            &original,
            &fixture.source.identity().await.unwrap()
        ));
        store.install(&epoch_package(2, 2, response)).unwrap();
        let refreshed = fixture.source.identity().await.unwrap();
        assert_eq!(refreshed.device_id, "555");
        assert_eq!(refreshed.registration_epoch, 2);
        assert!(!Arc::ptr_eq(&original, &refreshed));
        assert_eq!(original.device_id, "333");
        profile.saved.notified().await;
        assert_eq!(
            serde_json::from_slice::<Value>(&profile.load().unwrap().unwrap()).unwrap()["registration_epoch"],
            2
        );
        let mut reopened = self::fixture("", 200, GOOD, false, "", Some(profile)).await;
        Arc::get_mut(&mut reopened.source).unwrap().providers = Some(store);
        assert_eq!(
            reopened.source.identity().await.unwrap().registration_epoch,
            2
        );
        assert_eq!(reopened.registers.load(Ordering::SeqCst), 0);
    }

    #[tokio::test]
    async fn failed_epoch_refresh_keeps_old_identity_and_obeys_cooldown() {
        let mut fixture = fixture(
            r#"{"device_id":333,"install_id":444}"#,
            200,
            GOOD,
            false,
            "",
            None,
        )
        .await;
        let root = tempfile::tempdir().unwrap();
        let store = Arc::new(ProviderStore::new(
            root.path(),
            ed25519_dalek::SigningKey::from_bytes(&[64; 32]).verifying_key(),
        ));
        Arc::get_mut(&mut fixture.source).unwrap().providers = Some(store.clone());
        let original = fixture.source.identity().await.unwrap();
        fixture.source.session.lock().await.retry_after = None;
        store
            .install(&epoch_package(
                2,
                1,
                r#"{"action":"failed","error":{"reason":"model","detail":"invalid_response"}}"#,
            ))
            .unwrap();
        assert!(fixture.source.identity().await.is_err());
        assert!(Arc::ptr_eq(
            &original,
            &fixture.source.identity().await.unwrap()
        ));
        assert_eq!(store.active().unwrap().registration_epoch(), 2);
    }
}
