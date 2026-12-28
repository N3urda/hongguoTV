// SPDX-License-Identifier: GPL-3.0-only
//! Secrets are stored separately; views, reports and error messages never contain them.
use super::{Run, now};
use anyhow::{Result, ensure};
use reqwest::{
    Client, Url,
    header::{HeaderName, HeaderValue},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    io::Write,
    path::{Path, PathBuf},
    sync::Mutex,
    time::Duration,
};
use uuid::Uuid;

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Format {
    #[default]
    Generic,
    Feishu,
    Dingtalk,
    Wecom,
}
#[derive(Clone, Default, Deserialize, Serialize)]
struct Config {
    enabled: bool,
    url: String,
    headers: BTreeMap<String, String>,
    format: Format,
    destination: String,
}
#[derive(Clone, Default, Serialize)]
pub(super) struct View {
    pub enabled: bool,
    pub configured: bool,
    pub format: Format,
    pub header_names: Vec<String>,
    pub error: Option<String>,
}
#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields)]
pub(super) struct WriteConfig {
    pub enabled: bool,
    pub url: Option<String>,
    #[serde(default)]
    pub remove: bool,
    pub format: Option<Format>,
    pub headers: Option<BTreeMap<String, String>>,
}
#[derive(Clone, Debug, Deserialize, Serialize)]
pub(in crate::server) struct Delivery {
    pub state: String,
    pub attempts: u8,
    pub last_attempt_ms: Option<u64>,
    pub next_retry_ms: Option<u64>,
    pub delivered_ms: Option<u64>,
    pub error: Option<String>,
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub destination: String,
}
impl Default for Delivery {
    fn default() -> Self {
        Self {
            state: "not_configured".into(),
            attempts: 0,
            last_attempt_ms: None,
            next_retry_ms: None,
            delivered_ms: None,
            error: None,
            id: String::new(),
            destination: String::new(),
        }
    }
}
pub(super) struct Webhook {
    path: PathBuf,
    config: Mutex<Config>,
    load_error: Mutex<Option<String>>,
    client: Client,
}
impl Webhook {
    pub fn open(dir: &Path) -> Self {
        let path = dir.join("source-health-webhook.json");
        let (config, error) = match std::fs::metadata(&path) {
            Ok(m) if m.len() <= 32768 => match std::fs::read(&path)
                .ok()
                .and_then(|b| serde_json::from_slice::<Config>(&b).ok())
            {
                Some(config) if validate(&config).is_ok() => (config, None),
                _ => (
                    Config::default(),
                    Some("Webhook 配置无法读取，原文件仍保留".into()),
                ),
            },
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (Config::default(), None),
            _ => (
                Config::default(),
                Some("Webhook 配置无法读取，原文件仍保留".into()),
            ),
        };
        Self {
            path,
            config: Mutex::new(config),
            load_error: Mutex::new(error),
            client: Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .connect_timeout(Duration::from_secs(4))
                .timeout(Duration::from_secs(10))
                .build()
                .expect("HTTP client configuration"),
        }
    }
    pub fn view(&self) -> View {
        let c = self.config.lock().unwrap();
        View {
            enabled: c.enabled,
            configured: !c.url.is_empty(),
            format: c.format,
            header_names: c.headers.keys().cloned().collect(),
            error: self.load_error.lock().unwrap().clone(),
        }
    }
    pub fn save(&self, input: WriteConfig) -> Result<()> {
        let mut current = self.config.lock().unwrap();
        let mut c = current.clone();
        if input.remove {
            c = Config::default();
        } else {
            c.enabled = input.enabled;
            if let Some(url) = input.url.filter(|u| !u.trim().is_empty()) {
                c.url = url.trim().into();
            }
            if let Some(headers) = input.headers {
                c.headers = headers;
            }
            if let Some(format) = input.format {
                c.format = format;
            }
            ensure!(!c.enabled || !c.url.is_empty(), "请先填写 Webhook 地址");
        }
        validate(&c)?;
        if c.url != current.url || c.headers != current.headers || c.destination.is_empty() {
            c.destination = Uuid::new_v4().to_string();
        }
        std::fs::create_dir_all(self.path.parent().unwrap())
            .map_err(|_| anyhow::anyhow!("Webhook 配置保存失败"))?;
        let mut temp = tempfile::NamedTempFile::new_in(self.path.parent().unwrap())
            .map_err(|_| anyhow::anyhow!("Webhook 配置保存失败"))?;
        temp.write_all(&serde_json::to_vec(&c)?)
            .map_err(|_| anyhow::anyhow!("Webhook 配置保存失败"))?;
        temp.as_file()
            .sync_all()
            .map_err(|_| anyhow::anyhow!("Webhook 配置保存失败"))?;
        temp.persist(&self.path)
            .map_err(|_| anyhow::anyhow!("Webhook 配置保存失败"))?;
        *current = c;
        *self.load_error.lock().unwrap() = None;
        Ok(())
    }
    pub fn pending(&self, run_id: &str) -> Delivery {
        let c = self.config.lock().unwrap();
        if !c.enabled || c.url.is_empty() {
            return Delivery::default();
        }
        Delivery {
            state: "pending".into(),
            id: format!("hongguo-health-{run_id}"),
            destination: c.destination.clone(),
            next_retry_ms: Some(now()),
            ..Default::default()
        }
    }
    pub fn compatible(&self, d: &Delivery) -> bool {
        let c = self.config.lock().unwrap();
        c.enabled && !c.url.is_empty() && c.destination == d.destination
    }
    pub async fn send(&self, run: &Run, d: &Delivery, test: bool) -> Result<()> {
        let c = self.config.lock().unwrap().clone();
        ensure!(!c.url.is_empty() && (test || c.enabled), "尚未启用 Webhook");
        ensure!(
            test || c.destination == d.destination,
            "Webhook 地址已变更，本次旧通知已取消"
        );
        let report = report(run, test);
        let text = report["text"].as_str().unwrap_or_default();
        let body = match c.format {
            Format::Generic => report,
            Format::Feishu => json!({"msg_type":"text","content":{"text":text}}),
            Format::Dingtalk | Format::Wecom => json!({"msgtype":"text","text":{"content":text}}),
        };
        let mut request = self
            .client
            .post(&c.url)
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", &d.id)
            .header("X-Hongguo-Event-Id", &d.id)
            .body(serde_json::to_vec(&body)?);
        for (name, value) in &c.headers {
            request = request.header(name, value);
        }
        let response = request
            .send()
            .await
            .map_err(|_| anyhow::anyhow!("推送未确认送达；网络异常或超时，重试可能产生重复通知"))?;
        ensure!(
            response.status().is_success(),
            "Webhook 返回 HTTP {}，未确认送达",
            response.status().as_u16()
        );
        if !matches!(c.format, Format::Generic) {
            let bytes = hongguo_playback::source::read_limited(response, 8192)
                .await
                .map_err(|_| anyhow::anyhow!("Webhook 回执不完整，未确认送达"))?;
            let result: Value = serde_json::from_slice(&bytes)
                .map_err(|_| anyhow::anyhow!("Webhook 回执格式异常，未确认送达"))?;
            let code = match c.format {
                Format::Feishu => result.get("code").or_else(|| result.get("StatusCode")),
                _ => result.get("errcode"),
            };
            ensure!(
                code.and_then(Value::as_i64) == Some(0),
                "Webhook 服务拒绝了通知，请检查配置"
            );
        }
        Ok(())
    }
}
fn validate(c: &Config) -> Result<()> {
    ensure!(c.headers.len() <= 8, "Webhook 最多设置 8 个自定义请求头");
    for (name, value) in &c.headers {
        ensure!(
            name.len() <= 64
                && value.len() <= 2048
                && HeaderName::from_bytes(name.as_bytes()).is_ok()
                && HeaderValue::from_str(value).is_ok(),
            "Webhook 请求头格式无效"
        );
        ensure!(
            ![
                "host",
                "content-length",
                "content-type",
                "connection",
                "transfer-encoding",
                "idempotency-key",
                "x-hongguo-event-id"
            ]
            .contains(&name.to_ascii_lowercase().as_str()),
            "Webhook 请求头不能覆盖传输或事件标识"
        );
    }
    if c.url.is_empty() {
        return Ok(());
    }
    ensure!(c.url.len() <= 4096, "Webhook 地址过长");
    let url = Url::parse(&c.url).map_err(|_| anyhow::anyhow!("Webhook 地址格式无效"))?;
    let permitted = url.scheme() == "https"
        || cfg!(test) && url.scheme() == "http" && url.host_str() == Some("127.0.0.1");
    ensure!(
        permitted
            && url.host().is_some()
            && url.username().is_empty()
            && url.password().is_none()
            && url.fragment().is_none(),
        "Webhook 需使用不含用户名密码或片段的 HTTPS 地址"
    );
    Ok(())
}
fn report(run: &Run, test: bool) -> Value {
    let label = if test {
        "Webhook 测试"
    } else {
        "每日可用性检查"
    };
    let status = super::run_availability(run);
    let failures:Vec<Value>=run.rows.iter().filter(|r|r.status=="failed").map(|r|json!({"series_id":r.series_id,"episode_id":r.episode_id,"stage":r.stage,"error":r.error})).collect();
    json!({"event":if test {"hongguo.health.test"}else{"hongguo.health.result"},"event_id":format!("hongguo-health-{}",run.id),"run_id":run.id,"status":status,"started_ms":run.started_ms,"finished_ms":run.finished_ms,"rule_revision":run.rule_revision,"rules_verified":run.rules_verified,"passed":run.summary.passed,"failed":run.summary.failed,"failures":failures,"text":format!("红果短剧 {label}：{status}。通过 {} 项，失败 {} 项。检查记录 {}。",run.summary.passed,run.summary.failed,run.id)})
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn secrets_are_private_retained_when_blank_and_explicitly_removed() {
        let dir = tempfile::tempdir().unwrap();
        let hook = Webhook::open(dir.path());
        hook.save(WriteConfig {
            enabled: true,
            url: Some("https://example.test/webhook/secret-path?token=secret-query".into()),
            headers: Some(BTreeMap::from([(
                "Authorization".into(),
                "Bearer secret-header".into(),
            )])),
            format: Some(Format::Generic),
            ..Default::default()
        })
        .unwrap();
        let view = serde_json::to_string(&hook.view()).unwrap();
        for private in [
            "secret-path",
            "secret-query",
            "secret-header",
            "example.test",
        ] {
            assert!(!view.contains(private));
        }
        assert!(hook.view().configured);
        assert_eq!(hook.view().header_names, vec!["Authorization"]);
        let old = hook.config.lock().unwrap().destination.clone();
        hook.save(WriteConfig {
            enabled: true,
            url: Some(" ".into()),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(hook.config.lock().unwrap().destination, old);
        assert!(hook.config.lock().unwrap().url.contains("secret-path"));
        let reloaded = Webhook::open(dir.path());
        assert!(reloaded.view().configured);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(&hook.path).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        hook.save(WriteConfig {
            remove: true,
            ..Default::default()
        })
        .unwrap();
        assert!(!hook.view().configured);
        let stored = std::fs::read_to_string(&hook.path).unwrap();
        assert!(!stored.contains("secret-"));
    }
    #[test]
    fn rejects_unsafe_or_unbounded_webhook_configuration() {
        let dir = tempfile::tempdir().unwrap();
        let hook = Webhook::open(dir.path());
        for url in [
            "http://example.test/path",
            "file:///tmp/token",
            "https://user:password@example.test/",
            "https://example.test/#fragment",
        ] {
            assert!(
                hook.save(WriteConfig {
                    enabled: true,
                    url: Some(url.into()),
                    ..Default::default()
                })
                .is_err()
            );
        }
        assert!(
            hook.save(WriteConfig {
                enabled: true,
                url: Some("https://example.test/".into()),
                headers: Some(BTreeMap::from([("Host".into(), "another.test".into())])),
                ..Default::default()
            })
            .is_err()
        );
    }
}
