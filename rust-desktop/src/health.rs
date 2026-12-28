// SPDX-License-Identifier: GPL-3.0-only
//! Bounded diagnostics of the same anonymous catalog, provider and MP4 path used by playback.
//! Reports deliberately contain neither transport URLs nor device/account credentials.
use super::{ApiError, ApiResult, App};
use crate::catalog::{Category, Site, valid_id};
use anyhow::{Result, ensure};
use axum::{Json, extract::State, http::StatusCode};
use hongguo_playback::{
    range::ByteRange,
    registered::{PlaybackError, RegisteredSource},
    social::Social,
    source::{RemoteMp4, SelectedSource, read_limited},
};
use serde::{Deserialize, Serialize};
use std::{
    future::Future,
    io::Write,
    path::{Path, PathBuf},
    pin::Pin,
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

#[path = "health_schedule.rs"]
mod schedule;
#[path = "health_webhook.rs"]
mod webhook;
use hongguo_playback::provider::ProviderStore;

const MAX_SERIES: usize = 5;
const MAX_HISTORY: usize = 512;
const MAX_STORE: u64 = 16 * 1024 * 1024;
const STAGE_TIMEOUT: Duration = Duration::from_secs(30);
type Pending<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(default)]
struct Settings {
    enabled: bool,
    daily_time: String,
    series_ids: Vec<String>,
}
impl Default for Settings {
    fn default() -> Self {
        Self {
            enabled: true,
            daily_time: "09:00".into(),
            series_ids: vec![],
        }
    }
}
impl Settings {
    fn validate(&mut self) -> Result<()> {
        schedule::minutes(&self.daily_time)?;
        validate_ids(&mut self.series_ids)
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct SettingsWrite {
    enabled: bool,
    daily_time: String,
    series_ids: Vec<String>,
    webhook: Option<webhook::WriteConfig>,
}
#[derive(Serialize)]
pub(super) struct SettingsView {
    enabled: bool,
    daily_time: String,
    timezone: &'static str,
    series_ids: Vec<String>,
    webhook: webhook::View,
}
#[derive(Serialize)]
pub(super) struct Availability {
    status: String,
    checked_ms: Option<u64>,
    reason: String,
    passed: usize,
    failed: usize,
}
#[derive(Serialize)]
pub(super) struct SnapshotView {
    settings: SettingsView,
    next_run_ms: Option<u64>,
    active: Option<Run>,
    history: Vec<Run>,
    storage_error: Option<String>,
    availability: Availability,
    last_webhook_test: Option<webhook::Delivery>,
}
// Public status is an explicit allowlist, independent of the administrative snapshot.
#[derive(Serialize)]
pub(super) struct PublicSnapshot {
    settings: PublicSettings,
    next_run_ms: Option<u64>,
    availability: PublicAvailability,
    active: Option<PublicRun>,
    history: Vec<PublicRun>,
}
#[derive(Serialize)]
struct PublicSettings {
    enabled: bool,
    daily_time: String,
    timezone: &'static str,
}
#[derive(Serialize)]
struct PublicAvailability {
    status: String,
    checked_ms: Option<u64>,
    reason: String,
    passed: usize,
    failed: usize,
}
#[derive(Serialize)]
struct PublicSummary {
    passed: usize,
    failed: usize,
}
#[derive(Serialize)]
struct PublicRun {
    started_ms: u64,
    finished_ms: Option<u64>,
    status: String,
    trigger: String,
    rule_revision: Option<u64>,
    rules_verified: bool,
    series_ids: Vec<String>,
    summary: PublicSummary,
    registration_check: Option<PublicStage>,
    rows: Vec<PublicRow>,
}
#[derive(Serialize)]
struct PublicStage {
    stage: String,
    status: String,
    duration_ms: u64,
    error: Option<&'static str>,
}
#[derive(Serialize)]
struct PublicRow {
    series_id: String,
    title: String,
    episode_id: Option<String>,
    episode_number: Option<usize>,
    stage: String,
    status: String,
    duration_ms: u64,
    error: Option<&'static str>,
    quality: Option<u16>,
    bytes_read: usize,
    stages: Vec<PublicStage>,
}
fn public_error(stage: &str) -> &'static str {
    match stage {
        "rules" => "最新规则同步或执行未通过",
        "registration" => "本轮新设备注册未通过",
        "catalog" => "剧集目录获取未通过",
        "model" => "本集播放源获取未通过",
        "media" => "视频文件打开未通过",
        "read" => "视频片段读取未通过",
        _ => "检查未通过",
    }
}
impl From<&Stage> for PublicStage {
    fn from(stage: &Stage) -> Self {
        Self {
            stage: stage.stage.clone(),
            status: stage.status.clone(),
            duration_ms: stage.duration_ms,
            error: stage.error.as_ref().map(|_| public_error(&stage.stage)),
        }
    }
}
impl From<&Run> for PublicRun {
    fn from(run: &Run) -> Self {
        Self {
            started_ms: run.started_ms,
            finished_ms: run.finished_ms,
            status: run.status.clone(),
            trigger: run.trigger.clone(),
            rule_revision: run.rule_revision,
            rules_verified: run.rules_verified,
            series_ids: run.series_ids.clone(),
            summary: PublicSummary {
                passed: run.summary.passed,
                failed: run.summary.failed,
            },
            registration_check: run.registration_check.as_ref().map(Into::into),
            rows: run
                .rows
                .iter()
                .map(|row| PublicRow {
                    series_id: row.series_id.clone(),
                    title: row.title.clone(),
                    episode_id: row.episode_id.clone(),
                    episode_number: row.episode_number,
                    stage: row.stage.clone(),
                    status: row.status.clone(),
                    duration_ms: row.duration_ms,
                    error: row.error.as_ref().map(|_| public_error(&row.stage)),
                    quality: row.quality,
                    bytes_read: row.bytes_read,
                    stages: row.stages.iter().map(Into::into).collect(),
                })
                .collect(),
        }
    }
}
#[derive(Clone, Debug, Deserialize, Serialize)]
pub(super) struct Stage {
    pub stage: String,
    pub status: String,
    pub duration_ms: u64,
    pub error: Option<String>,
}
#[derive(Clone, Debug, Deserialize, Serialize)]
pub(super) struct Row {
    pub series_id: String,
    pub title: String,
    pub episode_id: Option<String>,
    pub episode_number: Option<usize>,
    #[serde(default)]
    pub rule_revision: Option<u64>,
    #[serde(default)]
    pub rule_revision_after: Option<u64>,
    #[serde(default)]
    pub rule_revision_after_recorded: bool,
    pub stage: String,
    pub status: String,
    pub duration_ms: u64,
    pub error: Option<String>,
    pub quality: Option<u16>,
    pub bytes_read: usize,
    pub stages: Vec<Stage>,
}
impl Row {
    fn new(
        series_id: String,
        title: String,
        episode_id: Option<String>,
        number: Option<usize>,
    ) -> Self {
        Self {
            series_id,
            title,
            episode_id,
            episode_number: number,
            rule_revision: None,
            rule_revision_after: None,
            rule_revision_after_recorded: false,
            stage: "catalog".into(),
            status: "passed".into(),
            duration_ms: 0,
            error: None,
            quality: None,
            bytes_read: 0,
            stages: vec![],
        }
    }
    fn record(&mut self, stage: &str, elapsed: u64, error: Option<String>) {
        self.stage = stage.into();
        self.duration_ms += elapsed;
        self.error = error.clone();
        self.status = if error.is_some() { "failed" } else { "passed" }.into();
        self.stages.push(Stage {
            stage: stage.into(),
            status: self.status.clone(),
            duration_ms: elapsed,
            error,
        });
    }
}
#[derive(Clone, Debug, Default, Deserialize, Serialize)]
pub(super) struct Summary {
    pub passed: usize,
    pub failed: usize,
}
#[derive(Clone, Debug, Deserialize, Serialize)]
pub(super) struct Run {
    pub id: String,
    pub started_ms: u64,
    pub finished_ms: Option<u64>,
    pub status: String,
    pub trigger: String,
    pub rule_revision: Option<u64>,
    pub series_ids: Vec<String>,
    pub rows: Vec<Row>,
    pub summary: Summary,
    #[serde(default)]
    pub rules_verified: bool,
    #[serde(default)]
    pub scheduled_day: Option<u64>,
    #[serde(default)]
    pub delivery: webhook::Delivery,
    #[serde(default)]
    pub registration_check: Option<Stage>,
}
#[derive(Clone, Default, Deserialize, Serialize)]
pub(super) struct Snapshot {
    settings: Settings,
    pub next_run_ms: Option<u64>,
    pub active: Option<Run>,
    pub history: Vec<Run>,
    #[serde(skip_deserializing)]
    pub storage_error: Option<String>,
    #[serde(default)]
    last_scheduled_day: Option<u64>,
    #[serde(default)]
    last_webhook_test: Option<webhook::Delivery>,
}
struct SampleSeries {
    title: String,
    episodes: Vec<(String, usize)>,
}
trait Probe: Send + Sync {
    fn revision(&self) -> Option<u64>;
    fn sync_latest(&self) -> Pending<'_, Result<u64>>;
    fn prepare_registration(&self) -> Pending<'_, Result<(), PlaybackError>> {
        Box::pin(async { Ok(()) })
    }
    fn discover(&self) -> Pending<'_, Result<Vec<String>>>;
    fn detail<'a>(&'a self, id: &'a str) -> Pending<'a, Result<SampleSeries>>;
    fn episode<'a>(&'a self, row: Row) -> Pending<'a, Row>;
}
struct ProbeSession {
    source: Arc<RegisteredSource>,
    social: Arc<Social>,
}
impl ProbeSession {
    fn fresh(provider: Option<Arc<ProviderStore>>) -> Result<Arc<Self>> {
        // Diagnostics never read or clear the player's persisted anonymous identity.
        let source = RegisteredSource::new()?;
        let source = Arc::new(match provider {
            Some(store) => source.with_provider_store(store),
            None => source,
        });
        let social = Arc::new(Social::new(source.clone())?);
        Ok(Arc::new(Self { source, social }))
    }
}
struct ProductionProbe {
    site: Site,
    session: Mutex<Option<Arc<ProbeSession>>>,
    media: reqwest::Client,
    provider: Option<Arc<ProviderStore>>,
}
impl ProductionProbe {
    fn session(&self) -> Result<Arc<ProbeSession>> {
        self.session
            .lock()
            .unwrap()
            .clone()
            .ok_or_else(|| anyhow::anyhow!("本轮检查尚未初始化设备会话"))
    }
}
impl Probe for ProductionProbe {
    fn sync_latest(&self) -> Pending<'_, Result<u64>> {
        Box::pin(async move {
            let store = self
                .provider
                .clone()
                .ok_or_else(|| anyhow::anyhow!("未配置规则更新渠道"))?;
            let revision = crate::updates::sync_latest_provider(store.clone()).await?;
            let session = ProbeSession::fresh(Some(store))?;
            *self.session.lock().unwrap() = Some(session);
            Ok(revision)
        })
    }
    fn prepare_registration(&self) -> Pending<'_, Result<(), PlaybackError>> {
        Box::pin(async move {
            let session = self.session().map_err(|_| PlaybackError::Preparation)?;
            session.source.prepare_registration().await
        })
    }
    fn revision(&self) -> Option<u64> {
        self.provider
            .as_ref()?
            .active()
            .map(|provider| provider.revision())
    }
    fn discover(&self) -> Pending<'_, Result<Vec<String>>> {
        Box::pin(async move {
            let mut categories = vec![];
            for category in [Category::Real, Category::Comic, Category::Ai] {
                let page = self.site.discover(category, 1).await?;
                categories.push(page.items.first().map(|series| series.id.clone()));
            }
            representative_ids(categories)
        })
    }
    fn detail<'a>(&'a self, id: &'a str) -> Pending<'a, Result<SampleSeries>> {
        Box::pin(async move {
            let session = self.session()?;
            let detail = self.site.full_detail(id, &session.social).await?;
            let available: Vec<_> = detail
                .episodes
                .iter()
                .filter(|e| e.available && e.full)
                .collect();
            ensure!(!available.is_empty(), "没有可取流分集");
            Ok(SampleSeries {
                title: detail.series.title,
                episodes: sample_indexes(available.len())
                    .into_iter()
                    .map(|i| (available[i].id.clone(), available[i].number))
                    .collect(),
            })
        })
    }
    fn episode<'a>(&'a self, mut row: Row) -> Pending<'a, Row> {
        Box::pin(async move {
            let session = match self.session() {
                Ok(session) => session,
                Err(_) => {
                    row.record("registration", 0, Some("本轮设备会话未就绪".into()));
                    return row;
                }
            };
            row.rule_revision = session.source.provider_revision();
            let start = Instant::now();
            let error =
                match tokio::time::timeout(STAGE_TIMEOUT, session.source.prepare_registration())
                    .await
                {
                    Ok(Ok(())) => None,
                    Ok(Err(e)) => Some(playback_error(e)),
                    Err(_) => Some("设备注册检查超时".into()),
                };
            row.record("registration", millis(start), error);
            if row.error.is_some() {
                return row;
            }
            let start = Instant::now();
            let episode = row.episode_id.as_deref().unwrap_or_default();
            let source =
                match tokio::time::timeout(STAGE_TIMEOUT, session.source.ladder(episode)).await {
                    Ok(Ok(ladder)) => match ladder.select(1080, None) {
                        Some(source) => source,
                        None => {
                            row.record(
                                "model",
                                millis(start),
                                Some("返回的模型没有可播放画质".into()),
                            );
                            return row;
                        }
                    },
                    Ok(Err(error)) => {
                        row.record("model", millis(start), Some(playback_error(error)));
                        return row;
                    }
                    Err(_) => {
                        row.record("model", millis(start), Some("取流检查超时".into()));
                        return row;
                    }
                };
            row.quality = Some(source.quality);
            row.record("model", millis(start), None);
            probe_media(self.media.clone(), &source, row).await
        })
    }
}

fn representative_ids(categories: Vec<Option<String>>) -> Result<Vec<String>> {
    ensure!(
        categories.len() == 3 && categories.iter().all(Option::is_some),
        "未完整取得真人剧、漫剧和 AI 剧抽样目录"
    );
    let mut ids = Vec::new();
    for id in categories.into_iter().flatten() {
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    Ok(ids)
}

async fn probe_media(client: reqwest::Client, source: &SelectedSource, mut row: Row) -> Row {
    let start = Instant::now();
    let media =
        match tokio::time::timeout(STAGE_TIMEOUT, RemoteMp4::open_source(client, source)).await {
            Ok(Ok(media)) => media,
            Ok(Err(_)) => {
                row.record(
                    "media",
                    millis(start),
                    Some("主备视频地址不可读，或 MP4 索引 / 解密信息异常".into()),
                );
                return row;
            }
            Err(_) => {
                row.record("media", millis(start), Some("打开视频检查超时".into()));
                return row;
            }
        };
    row.record("media", millis(start), None);
    let start = Instant::now();
    let length = media.size().min(65536) as usize;
    let result = tokio::time::timeout(STAGE_TIMEOUT, async {
        let response = media
            .read_range(ByteRange {
                start: 0,
                end: length as u64 - 1,
            })
            .await?;
        let bytes = read_limited(response, length).await?;
        ensure!(bytes.len() == length, "视频分段不完整");
        let decoded = media.decode_chunk(0, &bytes)?;
        ensure!(decoded.len() == length, "视频分段解密长度不符");
        Ok::<_, anyhow::Error>(decoded.len())
    })
    .await;
    let error = match result {
        Ok(Ok(bytes)) => {
            row.bytes_read = bytes;
            None
        }
        Ok(Err(_)) => Some("视频分段读取或解密失败".into()),
        Err(_) => Some("视频分段检查超时".into()),
    };
    row.record("read", millis(start), error);
    row
}

pub(super) struct Health {
    path: PathBuf,
    data: Mutex<Snapshot>,
    cancel: Mutex<Option<CancellationToken>>,
    probe: Arc<dyn Probe>,
    webhook: webhook::Webhook,
    delivery_gate: tokio::sync::Mutex<()>,
    stopping: CancellationToken,
}
impl Health {
    pub(super) fn open(
        data_dir: &Path,
        site: Site,
        _social: Arc<Social>,
        _source: Arc<RegisteredSource>,
        media: reqwest::Client,
        provider: Option<Arc<ProviderStore>>,
    ) -> Arc<Self> {
        Self::with_probe(
            data_dir,
            Arc::new(ProductionProbe {
                site,
                session: Mutex::new(None),
                media,
                provider,
            }),
        )
    }
    fn with_probe(data_dir: &Path, probe: Arc<dyn Probe>) -> Arc<Self> {
        let path = data_dir.join("source-health.json");
        let mut data = match std::fs::metadata(&path) {
            Ok(meta) if meta.len() <= MAX_STORE => std::fs::read(&path)
                .ok()
                .and_then(|b| serde_json::from_slice::<Snapshot>(&b).ok())
                .unwrap_or_else(|| Snapshot {
                    storage_error: Some("检查记录无法读取，原文件仍保留".into()),
                    ..Default::default()
                }),
            Ok(_) => Snapshot {
                storage_error: Some("检查记录超过大小限制，原文件仍保留".into()),
                ..Default::default()
            },
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Snapshot::default(),
            Err(_) => Snapshot {
                storage_error: Some("检查记录无法读取，原文件仍保留".into()),
                ..Default::default()
            },
        };
        if data.settings.validate().is_err() {
            data.settings = Settings {
                enabled: false,
                ..Settings::default()
            };
        }
        if let Some(mut active) = data.active.take() {
            active.status = "interrupted".into();
            active.finished_ms = Some(now());
            data.history.insert(0, active);
        }
        if data.last_scheduled_day.is_none() {
            data.last_scheduled_day = Some(
                data.history
                    .iter()
                    .filter(|run| run.trigger == "scheduled")
                    .map(|run| {
                        run.scheduled_day
                            .unwrap_or_else(|| schedule::day(run.started_ms))
                    })
                    .max()
                    .unwrap_or_else(|| schedule::day(now()).saturating_sub(1)),
            );
        }
        for run in &mut data.history {
            if run.delivery.state == "sending" {
                run.delivery.error =
                    Some("服务中断，上一推送是否送达未知；再次发送可能重复".into());
                if run.delivery.attempts < 3 {
                    run.delivery.state = "retrying".into();
                    run.delivery.next_retry_ms = Some(now() + 60_000);
                } else {
                    run.delivery.state = "failed".into();
                    run.delivery.next_retry_ms = None;
                }
            }
        }
        if let Some(test) = &mut data.last_webhook_test
            && test.state == "sending"
        {
            test.state = "failed".into();
            test.error = Some("服务中断，测试通知是否送达未知".into());
            test.next_retry_ms = None;
        }
        prune(&mut data);
        next_schedule(&mut data, now());
        let health = Arc::new(Self {
            path,
            data: Mutex::new(data),
            cancel: Mutex::new(None),
            probe,
            webhook: webhook::Webhook::open(data_dir),
            delivery_gate: tokio::sync::Mutex::new(()),
            stopping: CancellationToken::new(),
        });
        health.persist_current();
        health
    }
    pub(super) fn scheduler(self: &Arc<Self>) {
        let weak = Arc::downgrade(self);
        let stop = self.stopping.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! { _=stop.cancelled()=>return, _=tokio::time::sleep(Duration::from_secs(15))=>{} }
                let Some(health) = weak.upgrade() else {
                    return;
                };
                health.process_deliveries().await;
                let due = {
                    let data = health.data.lock().unwrap();
                    data.settings.enabled
                        && data.active.is_none()
                        && schedule::due_day(
                            now(),
                            schedule::minutes(&data.settings.daily_time).unwrap_or(540),
                            data.last_scheduled_day.unwrap_or(0),
                        )
                        .is_some()
                };
                if due {
                    let ids = health.data.lock().unwrap().settings.series_ids.clone();
                    let _ = health.start(ids, "scheduled");
                }
            }
        });
    }
    pub(super) async fn shutdown(&self) {
        self.stopping.cancel();
        self.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(12), async {
            loop {
                if self.data.lock().unwrap().active.is_none() {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
            let _guard = self.delivery_gate.lock().await;
        })
        .await;
        self.persist_current();
    }
    fn snapshot(&self) -> Snapshot {
        self.data.lock().unwrap().clone()
    }
    fn view(&self) -> SnapshotView {
        let mut data = self.snapshot();
        next_schedule(&mut data, now());
        let availability = availability(&data, now());
        SnapshotView {
            settings: SettingsView {
                enabled: data.settings.enabled,
                daily_time: data.settings.daily_time,
                timezone: "Asia/Shanghai",
                series_ids: data.settings.series_ids,
                webhook: self.webhook.view(),
            },
            next_run_ms: data.next_run_ms,
            active: data.active,
            history: data.history,
            storage_error: data.storage_error,
            availability,
            last_webhook_test: data.last_webhook_test,
        }
    }
    fn public_view(&self) -> PublicSnapshot {
        let mut data = self.snapshot();
        next_schedule(&mut data, now());
        let state = availability(&data, now());
        PublicSnapshot {
            settings: PublicSettings {
                enabled: data.settings.enabled,
                daily_time: data.settings.daily_time,
                timezone: "Asia/Shanghai",
            },
            next_run_ms: data.next_run_ms,
            availability: PublicAvailability {
                status: state.status,
                checked_ms: state.checked_ms,
                reason: state.reason,
                passed: state.passed,
                failed: state.failed,
            },
            active: data.active.as_ref().map(Into::into),
            history: data.history.iter().map(Into::into).collect(),
        }
    }
    fn settings(&self, input: SettingsWrite) -> Result<SnapshotView> {
        let mut settings = Settings {
            enabled: input.enabled,
            daily_time: input.daily_time,
            series_ids: input.series_ids,
        };
        settings.validate()?;
        let mut data = self.data.lock().unwrap();
        let mut next = data.clone();
        next.settings = settings;
        next_schedule(&mut next, now());
        if let Some(hook) = input.webhook {
            self.webhook.save(hook)?;
        }
        self.persist(&next)?;
        next.storage_error = None;
        *data = next;
        drop(data);
        Ok(self.view())
    }
    fn persist(&self, data: &Snapshot) -> Result<()> {
        let parent = self.path.parent().unwrap();
        std::fs::create_dir_all(parent)?;
        let bytes = serde_json::to_vec(data)?;
        ensure!(bytes.len() as u64 <= MAX_STORE, "检查记录超过大小限制");
        let mut temp = tempfile::NamedTempFile::new_in(parent)?;
        temp.write_all(&bytes)?;
        temp.as_file().sync_all()?;
        temp.persist(&self.path)?;
        Ok(())
    }
    fn persist_current(&self) {
        let mut data = self.data.lock().unwrap();
        if data.storage_error.is_some() {
            return;
        }
        if self.persist(&data).is_err() {
            data.storage_error = Some("检查结果未能保存到本机，请检查磁盘权限或空间".into());
        }
    }
    fn start(self: &Arc<Self>, mut ids: Vec<String>, trigger: &str) -> Result<Run> {
        ensure!(!self.stopping.is_cancelled(), "检查服务正在停止");
        validate_ids(&mut ids)?;
        let clock = now();
        let token = CancellationToken::new();
        let run = {
            let mut data = self.data.lock().unwrap();
            ensure!(data.active.is_none(), "已有检查正在运行");
            ensure!(
                data.storage_error.is_none(),
                "检查记录暂不可写，请先修复存储或保存配置"
            );
            let claimed = if trigger == "scheduled" {
                Some(
                    schedule::due_day(
                        clock,
                        schedule::minutes(&data.settings.daily_time)?,
                        data.last_scheduled_day.unwrap_or(0),
                    )
                    .ok_or_else(|| anyhow::anyhow!("今日检查已执行或尚未到时间"))?,
                )
            } else {
                None
            };
            let run = Run {
                id: Uuid::new_v4().to_string(),
                started_ms: clock,
                finished_ms: None,
                status: "running".into(),
                trigger: trigger.into(),
                rule_revision: None,
                series_ids: ids.clone(),
                rows: vec![],
                summary: Summary::default(),
                rules_verified: false,
                scheduled_day: claimed,
                delivery: webhook::Delivery::default(),
                registration_check: None,
            };
            let mut next = data.clone();
            if let Some(day) = claimed {
                next.last_scheduled_day = Some(next.last_scheduled_day.unwrap_or(0).max(day));
            }
            next.active = Some(run.clone());
            next_schedule(&mut next, clock);
            self.persist(&next)?;
            *data = next;
            *self.cancel.lock().unwrap() = Some(token.clone());
            run
        };
        let health = self.clone();
        tokio::spawn(async move {
            let status = tokio::select! {_=token.cancelled()=>"cancelled", completed=health.execute(ids)=>if completed {"completed"}else{"failed"}};
            health.finish(status);
            health.process_deliveries().await;
        });
        Ok(run)
    }
    async fn execute(&self, mut ids: Vec<String>) -> bool {
        let start = Instant::now();
        let expected =
            match tokio::time::timeout(Duration::from_secs(45), self.probe.sync_latest()).await {
                Ok(Ok(revision)) if self.probe.revision() == Some(revision) => revision,
                _ => {
                    let mut row = Row::new(String::new(), "最新规则检查".into(), None, None);
                    row.record(
                        "rules",
                        millis(start),
                        Some("无法同步或启用 GitHub 最新签名规则，本次未进行可用性判定".into()),
                    );
                    self.add_row(row);
                    return false;
                }
            };
        {
            let mut data = self.data.lock().unwrap();
            if let Some(run) = &mut data.active {
                run.rule_revision = Some(expected);
                run.rules_verified = true;
            }
        }
        self.persist_current();
        let registration_started = Instant::now();
        let registration_error =
            match tokio::time::timeout(STAGE_TIMEOUT, self.probe.prepare_registration()).await {
                Ok(Ok(())) => None,
                Ok(Err(error)) => Some(playback_error(error)),
                Err(_) => Some("新匿名设备注册检查超时".into()),
            };
        let registration_stage = Stage {
            stage: "registration".into(),
            status: if registration_error.is_some() {
                "failed"
            } else {
                "passed"
            }
            .into(),
            duration_ms: millis(registration_started),
            error: registration_error.clone(),
        };
        {
            let mut data = self.data.lock().unwrap();
            if let Some(run) = &mut data.active {
                run.registration_check = Some(registration_stage.clone());
            }
        }
        self.persist_current();
        if !self.latest_active(expected) {
            self.rules_lost(None);
            return false;
        }
        if let Some(error) = registration_error {
            let mut row = Row::new(String::new(), "新匿名设备注册".into(), None, None);
            row.rule_revision = Some(expected);
            row.rule_revision_after = Some(expected);
            row.rule_revision_after_recorded = true;
            row.record("registration", registration_stage.duration_ms, Some(error));
            self.add_row(row);
            return true;
        }
        if ids.is_empty() {
            let start = Instant::now();
            match tokio::time::timeout(Duration::from_secs(60), self.probe.discover()).await {
                Ok(Ok(found)) => ids = found,
                _ => {
                    let mut row = Row::new(String::new(), "自动抽样".into(), None, None);
                    row.record(
                        "catalog",
                        millis(start),
                        Some(
                            "无法读取真人剧、漫剧和 AI 剧目录，请检查网络或填写已知剧集编号".into(),
                        ),
                    );
                    self.add_row(row);
                    return true;
                }
            }
        }
        {
            let mut data = self.data.lock().unwrap();
            if let Some(run) = &mut data.active {
                run.series_ids = ids.clone();
            }
        }
        for id in ids {
            if !self.latest_active(expected) {
                self.rules_lost(None);
                return false;
            }
            let start = Instant::now();
            let sample = match tokio::time::timeout(STAGE_TIMEOUT, self.probe.detail(&id)).await {
                Ok(Ok(sample)) => sample,
                _ => {
                    let mut row = Row::new(id, "目录检查失败".into(), None, None);
                    row.record(
                        "catalog",
                        millis(start),
                        Some("完整分集目录不可用或为空；可能为网络、目录接口或注册失败".into()),
                    );
                    if !self.latest_active(expected) {
                        self.rules_lost(Some(row));
                        return false;
                    }
                    self.add_row(row);
                    continue;
                }
            };
            let catalog_ms = millis(start);
            for (episode, number) in sample.episodes {
                if !self.latest_active(expected) {
                    self.rules_lost(None);
                    return false;
                }
                let mut row = Row::new(
                    id.clone(),
                    sample.title.clone(),
                    Some(episode),
                    Some(number),
                );
                row.record("catalog", catalog_ms, None);
                let mut row = self.probe.episode(row).await;
                row.rule_revision_after = self.probe.revision();
                row.rule_revision_after_recorded = true;
                if !self.latest_active(expected) {
                    self.rules_lost(Some(row));
                    return false;
                }
                self.add_row(row);
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
        }
        if !self.latest_active(expected) {
            self.rules_lost(None);
            return false;
        }
        true
    }
    fn latest_active(&self, expected: u64) -> bool {
        self.probe.revision() == Some(expected)
    }
    fn rules_lost(&self, row: Option<Row>) {
        let mut row =
            row.unwrap_or_else(|| Row::new(String::new(), "最新规则检查".into(), None, None));
        row.record(
            "rules",
            0,
            Some("检查期间最新规则已失效或变更，本次不将内置规则或旧版本的结果判为正常".into()),
        );
        {
            let mut data = self.data.lock().unwrap();
            if let Some(run) = &mut data.active {
                run.rules_verified = false;
            }
        }
        self.add_row(row);
    }
    fn add_row(&self, row: Row) {
        {
            let mut data = self.data.lock().unwrap();
            if let Some(run) = &mut data.active {
                if row.status == "passed" {
                    run.summary.passed += 1
                } else {
                    run.summary.failed += 1
                }
                run.rows.push(row);
            }
        }
        self.persist_current();
    }
    fn finish(&self, status: &str) {
        let expected = self
            .data
            .lock()
            .unwrap()
            .active
            .as_ref()
            .and_then(|run| run.rule_revision);
        let status = if status == "completed" && expected.is_some_and(|v| !self.latest_active(v)) {
            self.rules_lost(None);
            "failed"
        } else {
            status
        };
        {
            let mut data = self.data.lock().unwrap();
            if let Some(mut run) = data.active.take() {
                run.status = status.into();
                run.finished_ms = Some(now());
                run.delivery = self.webhook.pending(&run.id);
                data.history.insert(0, run);
            }
            prune(&mut data);
            next_schedule(&mut data, now());
            *self.cancel.lock().unwrap() = None;
        }
        self.persist_current();
    }
    pub(super) fn cancel(&self) {
        if let Some(token) = &*self.cancel.lock().unwrap() {
            token.cancel();
        }
    }
    async fn process_deliveries(&self) {
        let Ok(_gate) = self.delivery_gate.try_lock() else {
            return;
        };
        loop {
            if self.stopping.is_cancelled() {
                return;
            }
            let run = {
                let mut data = self.data.lock().unwrap();
                let Some(index) = data.history.iter().position(|r| {
                    matches!(r.delivery.state.as_str(), "pending" | "retrying")
                        && r.delivery.next_retry_ms.is_some_and(|t| t <= now())
                }) else {
                    return;
                };
                let mut next = data.clone();
                let run = &mut next.history[index];
                if !self.webhook.compatible(&run.delivery) {
                    run.delivery.state = "cancelled".into();
                    run.delivery.error = Some("Webhook 已停用或变更，旧通知不再发送".into());
                    run.delivery.next_retry_ms = None;
                    if self.persist(&next).is_err() {
                        return;
                    }
                    *data = next;
                    continue;
                }
                run.delivery.state = "sending".into();
                run.delivery.attempts = run.delivery.attempts.saturating_add(1);
                run.delivery.last_attempt_ms = Some(now());
                run.delivery.next_retry_ms = None;
                let copy = run.clone();
                if self.persist(&next).is_err() {
                    return;
                }
                *data = next;
                copy
            };
            let result = self.webhook.send(&run, &run.delivery, false).await;
            {
                let mut data = self.data.lock().unwrap();
                if let Some(saved) = data.history.iter_mut().find(|r| r.id == run.id) {
                    match result {
                        Ok(()) => {
                            saved.delivery.state = "sent".into();
                            saved.delivery.delivered_ms = Some(now());
                            saved.delivery.error = None;
                        }
                        Err(error) => {
                            saved.delivery.error = Some(error.to_string());
                            if saved.delivery.attempts < 3 {
                                saved.delivery.state = "retrying".into();
                                saved.delivery.next_retry_ms = Some(
                                    now()
                                        + if saved.delivery.attempts == 1 {
                                            60_000
                                        } else {
                                            300_000
                                        },
                                );
                            } else {
                                saved.delivery.state = "failed".into();
                            }
                        }
                    }
                }
            }
            self.persist_current();
        }
    }
    async fn test_webhook(&self) -> Result<webhook::Delivery> {
        let _gate = self
            .delivery_gate
            .try_lock()
            .map_err(|_| anyhow::anyhow!("已有通知正在推送"))?;
        ensure!(self.webhook.view().configured, "请先保存 Webhook 地址");
        let run = Run {
            id: Uuid::new_v4().to_string(),
            started_ms: now(),
            finished_ms: Some(now()),
            status: "test".into(),
            trigger: "test".into(),
            rule_revision: None,
            series_ids: vec![],
            rows: vec![],
            summary: Summary::default(),
            rules_verified: false,
            scheduled_day: None,
            delivery: webhook::Delivery::default(),
            registration_check: None,
        };
        let mut delivery = webhook::Delivery {
            state: "sending".into(),
            id: format!("hongguo-health-{}", run.id),
            attempts: 1,
            last_attempt_ms: Some(now()),
            ..Default::default()
        };
        {
            let mut data = self.data.lock().unwrap();
            data.last_webhook_test = Some(delivery.clone());
            self.persist(&data)?;
        }
        match self.webhook.send(&run, &delivery, true).await {
            Ok(()) => {
                delivery.state = "sent".into();
                delivery.delivered_ms = Some(now());
            }
            Err(error) => {
                delivery.state = "failed".into();
                delivery.error = Some(error.to_string());
            }
        }
        {
            self.data.lock().unwrap().last_webhook_test = Some(delivery.clone());
        }
        self.persist_current();
        Ok(delivery)
    }
    fn retry_webhook(self: &Arc<Self>, id: &str) -> Result<()> {
        {
            let mut data = self.data.lock().unwrap();
            let mut next = data.clone();
            let run = next
                .history
                .iter_mut()
                .find(|r| r.id == id)
                .ok_or_else(|| anyhow::anyhow!("检查记录不存在"))?;
            ensure!(
                matches!(run.delivery.state.as_str(), "failed" | "retrying"),
                "这条通知当前不需要重试"
            );
            ensure!(
                self.webhook.compatible(&run.delivery),
                "Webhook 已变更，请运行一次新检查"
            );
            run.delivery.state = "pending".into();
            run.delivery.next_retry_ms = Some(now());
            self.persist(&next)?;
            *data = next;
        }
        let health = self.clone();
        tokio::spawn(async move {
            health.process_deliveries().await;
        });
        Ok(())
    }
}
fn next_schedule(data: &mut Snapshot, clock: u64) {
    data.next_run_ms = data.settings.enabled.then(|| {
        schedule::next(
            clock,
            schedule::minutes(&data.settings.daily_time).unwrap_or(540),
            data.last_scheduled_day
                .unwrap_or_else(|| schedule::day(clock).saturating_sub(1)),
        )
    });
}
fn prune(data: &mut Snapshot) {
    let since = now().saturating_sub(30 * schedule::DAY_MS);
    data.history.retain(|r| r.started_ms >= since);
    if data.history.len() > MAX_HISTORY {
        let mut days = std::collections::HashSet::new();
        let protected: std::collections::HashSet<_> = data
            .history
            .iter()
            .enumerate()
            .filter_map(|(i, run)| days.insert(schedule::day(run.started_ms)).then_some(i))
            .collect();
        let mut remaining = MAX_HISTORY.saturating_sub(protected.len());
        let mut index = 0;
        data.history.retain(|_| {
            let keep = protected.contains(&index) || remaining > 0;
            if !protected.contains(&index) && keep {
                remaining -= 1;
            }
            index += 1;
            keep
        });
    }
}
fn run_availability(run: &Run) -> &'static str {
    if run.status != "completed"
        || !run.rules_verified
        || run.rule_revision.is_none()
        || run.rows.is_empty()
    {
        "unknown"
    } else if run.summary.failed == 0 && run.summary.passed > 0 {
        "healthy"
    } else if run.summary.passed > 0 {
        "degraded"
    } else {
        "down"
    }
}
fn availability(data: &Snapshot, clock: u64) -> Availability {
    let Some(run) = data.history.first() else {
        return Availability {
            status: "unknown".into(),
            checked_ms: None,
            reason: "尚无检查结果".into(),
            passed: 0,
            failed: 0,
        };
    };
    let fresh = run
        .finished_ms
        .is_some_and(|t| clock.saturating_sub(t) <= 26 * 3_600_000);
    let status = if fresh {
        run_availability(run)
    } else {
        "unknown"
    };
    let reason = if !fresh {
        "检查结果已过期"
    } else if !run.rules_verified {
        "尚未验证 GitHub 最新规则下的可用性"
    } else if run.status != "completed" {
        "最近一次检查未完成"
    } else {
        match status {
            "healthy" => "本次抽样取流全部通过",
            "degraded" => "部分样本取流失败",
            "down" => "本次抽样全部取流失败",
            _ => "没有完成的取流样本",
        }
    };
    Availability {
        status: status.into(),
        checked_ms: run.finished_ms,
        reason: reason.into(),
        passed: run.summary.passed,
        failed: run.summary.failed,
    }
}
// Keep reporting independent of Display implementations: upstream details never enter history.
fn playback_error(error: PlaybackError) -> String {
    use hongguo_playback::model::ModelError;
    match error {
        PlaybackError::InvalidEpisode => "分集编号无效".into(),
        PlaybackError::Timeout => "注册源请求超时".into(),
        PlaybackError::Network => "无法连接注册源".into(),
        PlaybackError::HttpStatus(code) => format!("注册源请求失败（HTTP {code}）"),
        PlaybackError::RetryLater => "注册源要求稍后重试".into(),
        PlaybackError::EmptyResponse => "注册源返回空响应".into(),
        PlaybackError::ResponseTooLarge => "注册源响应超过大小限制".into(),
        PlaybackError::DeviceUnavailable => "设备身份暂不可用或注册冷却中".into(),
        PlaybackError::InvalidDeviceResponse => "设备注册响应格式异常".into(),
        PlaybackError::ProviderFailed => "规则执行失败，后续请求将使用备用版本".into(),
        PlaybackError::Preparation => "无法准备注册源请求".into(),
        PlaybackError::Model(model) => match model {
            ModelError::TooLarge => "播放信息超过大小限制".into(),
            ModelError::InvalidResponse => "播放信息格式异常".into(),
            ModelError::Rejected(code) => format!("上游拒绝播放请求（错误码 {code}）"),
            ModelError::EpisodeMissing => "模型响应缺少所请求分集".into(),
            ModelError::NoPlayableSource => "模型中没有兼容的可播放资源".into(),
        },
        _ => "注册源检查失败".into(),
    }
}
fn validate_ids(ids: &mut Vec<String>) -> Result<()> {
    ensure!(ids.len() <= MAX_SERIES, "每次最多检查 5 部剧");
    ensure!(
        ids.iter().all(|id| valid_id(id)),
        "请填写有效的数字剧集编号"
    );
    let mut unique = vec![];
    ids.retain(|id| {
        if unique.contains(id) {
            false
        } else {
            unique.push(id.clone());
            true
        }
    });
    Ok(())
}
fn sample_indexes(len: usize) -> Vec<usize> {
    if len == 0 {
        return vec![];
    }
    let mut indexes = vec![0, len / 2, len - 1];
    indexes.dedup();
    indexes
}
fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
fn millis(start: Instant) -> u64 {
    start.elapsed().as_millis() as u64
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Start {
    #[serde(default)]
    pub series_ids: Vec<String>,
}
pub(super) async fn public_snapshot(State(app): State<App>) -> Json<PublicSnapshot> {
    Json(app.health.public_view())
}
pub(super) async fn snapshot(State(app): State<App>) -> Json<SnapshotView> {
    Json(app.health.view())
}
pub(super) async fn settings(
    State(app): State<App>,
    Json(settings): Json<SettingsWrite>,
) -> ApiResult<Json<SnapshotView>> {
    app.health
        .settings(settings)
        .map(Json)
        .map_err(|e| ApiError::bad_request(e.to_string()))
}
pub(super) async fn start(
    State(app): State<App>,
    Json(input): Json<Start>,
) -> ApiResult<(StatusCode, Json<Run>)> {
    app.health
        .start(input.series_ids, "manual")
        .map(|run| (StatusCode::ACCEPTED, Json(run)))
        .map_err(|e| {
            if e.to_string() == "已有检查正在运行" {
                ApiError(StatusCode::CONFLICT, e.to_string())
            } else {
                ApiError::bad_request(e.to_string())
            }
        })
}
pub(super) async fn cancel(State(app): State<App>) -> (StatusCode, Json<serde_json::Value>) {
    app.health.cancel();
    (
        StatusCode::ACCEPTED,
        Json(serde_json::json!({"cancel_requested": true})),
    )
}

pub(super) async fn webhook_test(State(app): State<App>) -> ApiResult<Json<webhook::Delivery>> {
    app.health
        .test_webhook()
        .await
        .map(Json)
        .map_err(|e| ApiError::bad_request(e.to_string()))
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct RetryWebhook {
    run_id: String,
}
pub(super) async fn webhook_retry(
    State(app): State<App>,
    Json(input): Json<RetryWebhook>,
) -> ApiResult<Json<serde_json::Value>> {
    app.health
        .retry_webhook(&input.run_id)
        .map(|()| Json(serde_json::json!({"retry_requested":true})))
        .map_err(|e| ApiError::bad_request(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    struct Fake {
        calls: AtomicUsize,
        wait: bool,
        fail_catalog: bool,
    }
    impl Probe for Fake {
        fn sync_latest(&self) -> Pending<'_, Result<u64>> {
            Box::pin(async { Ok(42) })
        }
        fn revision(&self) -> Option<u64> {
            Some(42)
        }
        fn discover(&self) -> Pending<'_, Result<Vec<String>>> {
            Box::pin(async { Ok(vec!["123".into()]) })
        }
        fn detail<'a>(&'a self, _: &'a str) -> Pending<'a, Result<SampleSeries>> {
            Box::pin(async move {
                self.calls.fetch_add(1, Ordering::SeqCst);
                if self.wait {
                    std::future::pending::<()>().await;
                }
                ensure!(
                    !self.fail_catalog,
                    "secret upstream https://private.example/?token=secret"
                );
                Ok(SampleSeries {
                    title: "测试剧".into(),
                    episodes: vec![("456".into(), 1)],
                })
            })
        }
        fn episode<'a>(&'a self, mut row: Row) -> Pending<'a, Row> {
            Box::pin(async move {
                row.record("registration", 2, None);
                row.record("model", 5, None);
                row.record("media", 3, None);
                row.record("read", 6, None);
                row.bytes_read = 65536;
                row
            })
        }
    }
    fn fake(wait: bool, fail_catalog: bool) -> Arc<Fake> {
        Arc::new(Fake {
            calls: AtomicUsize::new(0),
            wait,
            fail_catalog,
        })
    }
    async fn finished(health: &Health) -> Snapshot {
        tokio::time::timeout(Duration::from_secs(3), async {
            loop {
                let snapshot = health.snapshot();
                if snapshot.active.is_none() {
                    return snapshot;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap()
    }
    #[test]
    fn bounded_and_deduplicated_samples_and_settings() {
        assert!(sample_indexes(0).is_empty());
        assert_eq!(sample_indexes(1), vec![0]);
        assert_eq!(sample_indexes(2), vec![0, 1]);
        assert_eq!(sample_indexes(153), vec![0, 76, 152]);
        let mut ids = vec!["123".into(), "123".into()];
        validate_ids(&mut ids).unwrap();
        assert_eq!(ids.len(), 1);
        assert!(validate_ids(&mut vec!["123".into(); 6]).is_err());
        assert!(validate_ids(&mut vec!["https://attacker".into()]).is_err());
        assert!(
            Settings {
                daily_time: "24:00".into(),
                ..Settings::default()
            }
            .validate()
            .is_err()
        );
        assert!(
            Settings {
                daily_time: "09:60".into(),
                ..Settings::default()
            }
            .validate()
            .is_err()
        );
    }
    #[tokio::test]
    async fn production_orchestrator_persists_samples_stage_results_and_revision() {
        let temp = tempfile::tempdir().unwrap();
        let probe = fake(false, false);
        let health = Health::with_probe(temp.path(), probe.clone());
        health.start(vec![], "manual").unwrap();
        let result = finished(&health).await;
        assert_eq!(probe.calls.load(Ordering::SeqCst), 1);
        assert_eq!(result.history[0].rule_revision, Some(42));
        assert_eq!(result.history[0].summary.passed, 1);
        assert_eq!(result.history[0].rows[0].stages.len(), 5);
        assert_eq!(result.history[0].rows[0].bytes_read, 65536);
        assert_eq!(result.history[0].series_ids, vec!["123"]);
        assert_eq!(result.history[0].status, "completed");
        assert!(result.history[0].finished_ms.unwrap() >= result.history[0].started_ms);
        let loaded = Health::with_probe(temp.path(), probe);
        assert_eq!(loaded.snapshot().history[0].id, result.history[0].id);
    }
    struct ChangingRevision {
        base: Fake,
        revision: AtomicUsize,
        fail: bool,
    }
    impl Probe for ChangingRevision {
        fn sync_latest(&self) -> Pending<'_, Result<u64>> {
            Box::pin(async { Ok(42) })
        }
        fn revision(&self) -> Option<u64> {
            match self.revision.load(Ordering::SeqCst) {
                0 => None,
                value => Some(value as u64),
            }
        }
        fn discover(&self) -> Pending<'_, Result<Vec<String>>> {
            self.base.discover()
        }
        fn detail<'a>(&'a self, id: &'a str) -> Pending<'a, Result<SampleSeries>> {
            self.base.detail(id)
        }
        fn episode<'a>(&'a self, mut row: Row) -> Pending<'a, Row> {
            Box::pin(async move {
                row.rule_revision = self.revision();
                self.revision.store(0, Ordering::SeqCst);
                if self.fail {
                    row.record("model", 5, Some("规则执行失败".into()));
                    row
                } else {
                    self.base.episode(row).await
                }
            })
        }
    }
    #[tokio::test]
    async fn records_and_persists_rule_state_changes_for_success_and_failure() {
        for fail in [false, true] {
            let temp = tempfile::tempdir().unwrap();
            let probe = Arc::new(ChangingRevision {
                base: Fake {
                    calls: AtomicUsize::new(0),
                    wait: false,
                    fail_catalog: false,
                },
                revision: AtomicUsize::new(42),
                fail,
            });
            let health = Health::with_probe(temp.path(), probe.clone());
            health.start(vec!["123".into()], "manual").unwrap();
            let result = finished(&health).await;
            let row = &result.history[0].rows[0];
            assert_eq!(row.rule_revision, Some(42));
            assert_eq!(row.rule_revision_after, None);
            assert!(row.rule_revision_after_recorded);
            assert_eq!(row.status, "failed");
            assert!(!result.history[0].rules_verified);
            assert_eq!(result.history[0].status, "failed");
            let reopened = Health::with_probe(temp.path(), probe);
            let persisted = reopened.snapshot();
            assert_eq!(persisted.history[0].rows[0].rule_revision, Some(42));
            assert_eq!(persisted.history[0].rows[0].rule_revision_after, None);
            assert!(persisted.history[0].rows[0].rule_revision_after_recorded);
        }
        let mut old =
            serde_json::to_value(Row::new("123".into(), "旧记录".into(), None, None)).unwrap();
        old.as_object_mut().unwrap().remove("rule_revision_after");
        old.as_object_mut()
            .unwrap()
            .remove("rule_revision_after_recorded");
        let historical: Row = serde_json::from_value(old).unwrap();
        assert!(!historical.rule_revision_after_recorded);
    }
    #[tokio::test]
    async fn failed_catalog_does_not_claim_stream_success_or_leak_upstream_details() {
        let temp = tempfile::tempdir().unwrap();
        let health = Health::with_probe(temp.path(), fake(false, true));
        health.start(vec!["123".into()], "manual").unwrap();
        let result = finished(&health).await;
        assert_eq!(result.history[0].summary.passed, 0);
        assert_eq!(result.history[0].summary.failed, 1);
        assert_eq!(result.history[0].rows[0].stage, "catalog");
        let json = serde_json::to_string(&result).unwrap();
        assert!(!json.contains("secret"));
        assert!(!json.contains("https://"));
    }
    #[tokio::test]
    async fn concurrent_run_rejected_and_cancelled_probe_stops_without_success() {
        let temp = tempfile::tempdir().unwrap();
        let health = Health::with_probe(temp.path(), fake(true, false));
        health.start(vec!["123".into()], "manual").unwrap();
        assert!(health.start(vec!["123".into()], "manual").is_err());
        tokio::time::sleep(Duration::from_millis(20)).await;
        health.cancel();
        let result = finished(&health).await;
        assert_eq!(result.history[0].status, "cancelled");
        assert_eq!(result.history[0].summary.passed, 0);
    }
    #[tokio::test]
    async fn crashed_active_run_is_recovered_as_interrupted_and_schedule_persists() {
        let temp = tempfile::tempdir().unwrap();
        let health = Health::with_probe(temp.path(), fake(true, false));
        health
            .settings(SettingsWrite {
                enabled: true,
                daily_time: "09:00".into(),
                series_ids: vec!["123".into()],
                webhook: None,
            })
            .unwrap();
        health.start(vec!["123".into()], "manual").unwrap();
        let reloaded = Health::with_probe(temp.path(), fake(false, false));
        let recovered = reloaded.snapshot();
        assert!(recovered.active.is_none());
        assert_eq!(recovered.history[0].status, "interrupted");
        assert!(recovered.settings.enabled);
        assert!(recovered.next_run_ms.is_some());
        health.cancel();
        finished(&health).await;
        let next = health.snapshot();
        assert_eq!(next.last_scheduled_day, recovered.last_scheduled_day);
        assert!(next.next_run_ms.is_some());
    }
    #[test]
    fn malformed_store_is_visible_and_not_overwritten_on_open() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("source-health.json");
        std::fs::write(&path, b"broken").unwrap();
        let health = Health::with_probe(temp.path(), fake(false, false));
        assert!(health.snapshot().storage_error.is_some());
        assert_eq!(std::fs::read(&path).unwrap(), b"broken");
    }
}

#[cfg(test)]
mod media_tests {
    use super::*;
    use hongguo_playback::source::PlaybackScope;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    async fn local_source(
        short_read: bool,
    ) -> (
        SelectedSource,
        tokio::task::JoinHandle<()>,
        Arc<Mutex<Vec<u64>>>,
    ) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/movie", listener.local_addr().unwrap())
            .parse()
            .unwrap();
        let lengths = Arc::new(Mutex::new(vec![]));
        let observed = lengths.clone();
        let task = tokio::spawn(async move {
            let mut bytes = vec![0; 128 * 1024];
            bytes[4..8].copy_from_slice(b"ftyp");
            loop {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut request = vec![];
                let mut byte = [0];
                while !request.ends_with(b"\r\n\r\n") {
                    if socket.read_exact(&mut byte).await.is_err() {
                        break;
                    }
                    request.push(byte[0]);
                }
                let request = String::from_utf8(request).unwrap();
                let range = request
                    .lines()
                    .find_map(|l| l.strip_prefix("range: "))
                    .unwrap();
                let part = ByteRange::from_header(range, bytes.len() as u64).unwrap();
                observed.lock().unwrap().push(part.length());
                let body_length = if short_read && part.length() > 32 {
                    part.length() - 1
                } else {
                    part.length()
                };
                socket.write_all(format!("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Range: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", part.content_range(bytes.len() as u64), body_length).as_bytes()).await.unwrap();
                socket
                    .write_all(&bytes[part.start as usize..(part.start + body_length) as usize])
                    .await
                    .unwrap();
            }
        });
        (
            SelectedSource {
                url,
                backup_url: None,
                referer: None,
                quality: 720,
                qualities: vec![720],
                scope: PlaybackScope::Full,
                key: None,
            },
            task,
            lengths,
        )
    }
    #[tokio::test]
    async fn real_mp4_range_probe_is_bounded_and_rejects_short_response() {
        for short in [false, true] {
            let (source, server, lengths) = local_source(short).await;
            let client = reqwest::Client::builder().no_proxy().build().unwrap();
            let row = probe_media(
                client,
                &source,
                Row::new("123".into(), "测试剧".into(), Some("456".into()), Some(1)),
            )
            .await;
            server.abort();
            assert_eq!(*lengths.lock().unwrap(), vec![32, 65536]);
            assert_eq!(row.stage, "read");
            if short {
                assert_eq!(row.status, "failed");
                assert_eq!(row.bytes_read, 0);
            } else {
                assert_eq!(row.status, "passed");
                assert_eq!(row.bytes_read, 65536);
            }
            assert!(!serde_json::to_string(&row).unwrap().contains("127.0.0.1"));
        }
    }
}

#[cfg(test)]
mod monitor_tests {
    use super::*;
    use axum::{Router, body::Bytes, http::HeaderMap, routing::post};
    use std::sync::atomic::{AtomicUsize, Ordering};
    struct ProbeFixture {
        calls: AtomicUsize,
        reject_sync: bool,
        registrations: AtomicUsize,
        reject_registration: bool,
    }
    impl Probe for ProbeFixture {
        fn revision(&self) -> Option<u64> {
            Some(91)
        }
        fn sync_latest(&self) -> Pending<'_, Result<u64>> {
            Box::pin(async move {
                ensure!(
                    !self.reject_sync,
                    "https://private.test/?token=never-report"
                );
                Ok(91)
            })
        }
        fn prepare_registration(&self) -> Pending<'_, Result<(), PlaybackError>> {
            Box::pin(async move {
                self.registrations.fetch_add(1, Ordering::SeqCst);
                if self.reject_registration {
                    Err(PlaybackError::InvalidDeviceResponse)
                } else {
                    Ok(())
                }
            })
        }
        fn discover(&self) -> Pending<'_, Result<Vec<String>>> {
            Box::pin(async { Ok(vec!["123".into()]) })
        }
        fn detail<'a>(&'a self, _: &'a str) -> Pending<'a, Result<SampleSeries>> {
            Box::pin(async move {
                self.calls.fetch_add(1, Ordering::SeqCst);
                Ok(SampleSeries {
                    title: "本地样本".into(),
                    episodes: vec![("456".into(), 1)],
                })
            })
        }
        fn episode<'a>(&'a self, mut row: Row) -> Pending<'a, Row> {
            Box::pin(async move {
                row.rule_revision = Some(91);
                row.record("read", 1, None);
                row.bytes_read = 65536;
                row
            })
        }
    }
    fn fixture(reject: bool) -> Arc<ProbeFixture> {
        Arc::new(ProbeFixture {
            calls: AtomicUsize::new(0),
            reject_sync: reject,
            registrations: AtomicUsize::new(0),
            reject_registration: false,
        })
    }
    async fn wait_for(health: &Health, predicate: impl Fn(&Snapshot) -> bool) {
        tokio::time::timeout(Duration::from_secs(4), async {
            loop {
                if predicate(&health.snapshot()) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
    }
    #[tokio::test]
    async fn public_snapshot_allowlist_removes_webhook_identifiers_and_private_error_details() {
        let dir = tempfile::tempdir().unwrap();
        let health = Health::with_probe(dir.path(), fixture(false));
        health.start(vec!["123".into()], "manual").unwrap();
        wait_for(&health, |s| s.active.is_none()).await;
        health
            .webhook
            .save(webhook::WriteConfig {
                enabled: false,
                url: Some("https://private-hook.example/secret-path?token=secret-token".into()),
                headers: Some(std::collections::BTreeMap::from([(
                    "Authorization".into(),
                    "Bearer secret-value".into(),
                )])),
                ..Default::default()
            })
            .unwrap();
        {
            let mut data = health.data.lock().unwrap();
            data.storage_error = Some("private-storage-error".into());
            let run = &mut data.history[0];
            run.id = "private-run-id".into();
            run.delivery.id = "private-event-id".into();
            run.delivery.error = Some("private-delivery-error".into());
            run.rows[0].error = Some("https://upstream.example/?token=private-upstream".into());
            run.rows[0].stages[0].error = Some("private-stage-error".into());
            data.last_webhook_test = Some(webhook::Delivery {
                error: Some("private-webhook-test".into()),
                ..Default::default()
            });
        }
        let public = serde_json::to_value(health.public_view()).unwrap();
        let encoded = serde_json::to_string(&public).unwrap();
        for marker in [
            "private-",
            "secret-",
            "Authorization",
            "webhook",
            "delivery",
            "storage_error",
            "last_scheduled_day",
            "scheduled_day",
        ] {
            assert!(!encoded.contains(marker), "public snapshot leaked {marker}");
        }
        assert!(public["settings"].get("series_ids").is_none());
        assert_eq!(public["history"][0]["rows"][0]["series_id"], "123");
        assert_eq!(
            public["history"][0]["rows"][0]["error"],
            "视频片段读取未通过"
        );
        assert!(public["history"][0].get("id").is_none());
        assert!(public["history"][0].get("rule_revision_after").is_none());
    }
    #[test]
    fn each_diagnostic_session_has_a_distinct_source_and_shared_social_context() {
        let first = ProbeSession::fresh(None).unwrap();
        let next = ProbeSession::fresh(None).unwrap();
        assert!(!Arc::ptr_eq(&first.source, &next.source));
        assert!(!Arc::ptr_eq(&first.social, &next.social));
        let reused = first.clone();
        assert!(Arc::ptr_eq(&first.source, &reused.source));
        assert!(Arc::ptr_eq(&first.social, &reused.social));
    }
    #[tokio::test]
    async fn registration_failure_is_reported_before_catalog_and_each_run_checks_registration() {
        let dir = tempfile::tempdir().unwrap();
        let probe = Arc::new(ProbeFixture {
            calls: AtomicUsize::new(0),
            reject_sync: false,
            registrations: AtomicUsize::new(0),
            reject_registration: true,
        });
        let health = Health::with_probe(dir.path(), probe.clone());
        for expected in 1..=2 {
            health.start(vec!["123".into()], "manual").unwrap();
            wait_for(&health, |s| s.active.is_none()).await;
            assert_eq!(probe.registrations.load(Ordering::SeqCst), expected);
            assert_eq!(probe.calls.load(Ordering::SeqCst), 0);
            let view = health.view();
            assert_eq!(view.availability.status, "down");
            assert!(view.history[0].rules_verified);
            assert_eq!(view.history[0].rows[0].stage, "registration");
            assert_eq!(
                view.history[0].registration_check.as_ref().unwrap().status,
                "failed"
            );
        }
    }
    #[tokio::test]
    async fn latest_sync_failure_is_unknown_and_never_runs_playback_or_leaks_error() {
        let dir = tempfile::tempdir().unwrap();
        let probe = fixture(true);
        let health = Health::with_probe(dir.path(), probe.clone());
        health.start(vec!["123".into()], "manual").unwrap();
        wait_for(&health, |s| s.active.is_none()).await;
        let view = health.view();
        assert_eq!(view.availability.status, "unknown");
        assert_eq!(probe.calls.load(Ordering::SeqCst), 0);
        assert_eq!(view.history[0].status, "failed");
        assert_eq!(view.history[0].rows[0].stage, "rules");
        assert!(!view.history[0].rules_verified);
        let json = serde_json::to_string(&view).unwrap();
        assert!(!json.contains("never-report"));
        assert!(!json.contains("private.test"));
    }
    #[tokio::test]
    async fn manual_check_never_suppresses_daily_schedule_and_scheduled_claim_survives_restart() {
        let dir = tempfile::tempdir().unwrap();
        let health = Health::with_probe(dir.path(), fixture(false));
        assert!(health.view().settings.enabled);
        assert_eq!(health.view().settings.daily_time, "09:00");
        health
            .settings(SettingsWrite {
                enabled: true,
                daily_time: "00:00".into(),
                series_ids: vec![],
                webhook: None,
            })
            .unwrap();
        let checkpoint = health.snapshot().last_scheduled_day;
        health.start(vec!["123".into()], "manual").unwrap();
        wait_for(&health, |s| s.active.is_none()).await;
        assert_eq!(health.snapshot().last_scheduled_day, checkpoint);
        let reopened = Health::with_probe(dir.path(), fixture(false));
        assert_eq!(reopened.snapshot().last_scheduled_day, checkpoint);
        reopened.start(vec!["123".into()], "scheduled").unwrap();
        wait_for(&reopened, |s| s.active.is_none()).await;
        for enabled in [false, true] {
            reopened
                .settings(SettingsWrite {
                    enabled,
                    daily_time: "00:01".into(),
                    series_ids: vec![],
                    webhook: None,
                })
                .unwrap();
        }
        assert!(reopened.start(vec![], "scheduled").is_err());
        assert_eq!(
            schedule::day(reopened.view().next_run_ms.unwrap()),
            schedule::day(now()) + 1
        );
        reopened.start(vec!["123".into()], "manual").unwrap();
        wait_for(&reopened, |s| s.active.is_none()).await;
        assert_eq!(
            reopened.snapshot().last_scheduled_day,
            Some(schedule::day(now()))
        );
        assert_eq!(reopened.view().availability.status, "healthy");
    }
    #[test]
    fn automatic_sample_requires_all_three_catalog_categories() {
        assert!(representative_ids(vec![Some("1".into()), None, Some("3".into())]).is_err());
        assert!(representative_ids(vec![Some("1".into())]).is_err());
        assert_eq!(
            representative_ids(vec![Some("1".into()), Some("2".into()), Some("3".into())]).unwrap(),
            vec!["1", "2", "3"]
        );
    }
    #[test]
    fn legacy_interval_setting_migrates_without_enabling_an_explicitly_disabled_plan() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("source-health.json"),br#"{"settings":{"enabled":false,"interval_hours":6,"series_ids":[]},"next_run_ms":null,"active":null,"history":[],"storage_error":null}"#).unwrap();
        let health = Health::with_probe(dir.path(), fixture(false));
        assert!(!health.view().settings.enabled);
        assert_eq!(health.view().settings.daily_time, "09:00");
        assert!(health.view().next_run_ms.is_none());
    }
    #[tokio::test]
    async fn webhook_failure_and_retry_are_persisted_and_reuse_event_id_without_secrets() {
        let dir = tempfile::tempdir().unwrap();
        let health = Health::with_probe(dir.path(), fixture(false));
        let observed: Arc<Mutex<Vec<(String, String)>>> = Arc::default();
        let captured = observed.clone();
        let app = Router::new().route(
            "/notify",
            post(move |headers: HeaderMap, body: Bytes| {
                let seen = captured.clone();
                async move {
                    let mut seen = seen.lock().unwrap();
                    seen.push((
                        headers
                            .get("idempotency-key")
                            .unwrap()
                            .to_str()
                            .unwrap()
                            .to_string(),
                        String::from_utf8(body.to_vec()).unwrap(),
                    ));
                    if seen.len() == 1 {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        StatusCode::OK
                    }
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        health
            .webhook
            .save(webhook::WriteConfig {
                enabled: true,
                url: Some(format!("http://{addr}/notify?secret=hidden")),
                headers: Some(std::collections::BTreeMap::from([(
                    "Authorization".into(),
                    "Bearer hidden-header".into(),
                )])),
                ..Default::default()
            })
            .unwrap();
        health.start(vec!["123".into()], "manual").unwrap();
        wait_for(&health, |s| {
            s.history
                .first()
                .is_some_and(|r| r.delivery.state == "retrying")
        })
        .await;
        let first = health.snapshot().history[0].clone();
        assert_eq!(first.delivery.attempts, 1);
        assert!(first.delivery.error.as_ref().unwrap().contains("HTTP 503"));
        let saved = std::fs::read_to_string(dir.path().join("source-health.json")).unwrap();
        assert!(!saved.contains("hidden"));
        assert!(!saved.contains(&addr.to_string()));
        {
            health.data.lock().unwrap().history[0]
                .delivery
                .next_retry_ms = Some(now());
        }
        health.process_deliveries().await;
        let second = health.snapshot().history[0].clone();
        assert_eq!(second.delivery.state, "sent");
        assert_eq!(second.delivery.attempts, 2);
        assert!(second.delivery.delivered_ms.is_some());
        let sent = observed.lock().unwrap();
        assert_eq!(sent.len(), 2);
        assert_eq!(sent[0].0, sent[1].0);
        assert_eq!(sent[0].1, sent[1].1);
        assert!(!sent[0].1.contains("hidden"));
        drop(sent);
        server.abort();
        let reopened = Health::with_probe(dir.path(), fixture(false));
        assert_eq!(reopened.snapshot().history[0].delivery.state, "sent");
    }
    #[tokio::test]
    async fn interrupted_notification_never_claims_delivery_or_exceeds_automatic_attempt_limit() {
        let dir = tempfile::tempdir().unwrap();
        let health = Health::with_probe(dir.path(), fixture(false));
        health.start(vec!["123".into()], "manual").unwrap();
        wait_for(&health, |s| s.active.is_none()).await;
        {
            let mut data = health.data.lock().unwrap();
            data.history[0].delivery = webhook::Delivery {
                state: "sending".into(),
                attempts: 3,
                id: "stable-event".into(),
                ..Default::default()
            };
            data.last_webhook_test = Some(webhook::Delivery {
                state: "sending".into(),
                attempts: 1,
                ..Default::default()
            });
            health.persist(&data).unwrap();
        }
        let reopened = Health::with_probe(dir.path(), fixture(false));
        let data = reopened.snapshot();
        assert_eq!(data.history[0].delivery.state, "failed");
        assert_eq!(data.history[0].delivery.attempts, 3);
        assert!(data.history[0].delivery.next_retry_ms.is_none());
        assert!(data.history[0].delivery.delivered_ms.is_none());
        assert_eq!(data.last_webhook_test.unwrap().state, "failed");
    }
    #[tokio::test]
    async fn webhook_test_checks_business_receipt_and_never_follows_redirects() {
        for (code, body) in [
            (StatusCode::OK, "{\"code\":123,\"msg\":\"secret-details\"}"),
            (StatusCode::TEMPORARY_REDIRECT, ""),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let health = Health::with_probe(dir.path(), fixture(false));
            let calls = Arc::new(AtomicUsize::new(0));
            let count = calls.clone();
            let app = Router::new().route(
                "/",
                post(move || {
                    let count = count.clone();
                    async move {
                        count.fetch_add(1, Ordering::SeqCst);
                        (code, [("Location", "http://127.0.0.1:1/never")], body)
                    }
                }),
            );
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
            health
                .webhook
                .save(webhook::WriteConfig {
                    enabled: true,
                    url: Some(format!("http://{addr}/")),
                    format: Some(webhook::Format::Feishu),
                    ..Default::default()
                })
                .unwrap();
            let delivered = health.test_webhook().await.unwrap();
            assert_eq!(delivered.state, "failed");
            assert_eq!(calls.load(Ordering::SeqCst), 1);
            assert!(
                !serde_json::to_string(&delivered)
                    .unwrap()
                    .contains("secret-details")
            );
            assert_eq!(health.snapshot().last_webhook_test.unwrap().state, "failed");
            server.abort();
        }
    }
}
