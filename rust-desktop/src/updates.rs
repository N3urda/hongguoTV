// SPDX-License-Identifier: GPL-3.0-only
use anyhow::{Context, Result, ensure};
use hongguo_playback::{
    provider::{MAX_PACKAGE_BYTES, ProviderStore},
    update_routes::UpdateRoute,
};
use reqwest::{Client, Url};
use semver::Version;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{sync::Arc, time::Duration};
use tokio::io::{AsyncSeekExt, AsyncWriteExt};

use crate::catalog::read_limited;

pub const PROJECT: &str = "https://github.com/N3urda/hongguoTV";
const RELEASES: &str = "https://api.github.com/repos/N3urda/hongguoTV/releases?per_page=30";
const VERSION: &str = env!("CARGO_PKG_VERSION");
const MAX_INSTALLER_BYTES: u64 = 256 * 1024 * 1024;

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    draft: bool,
    prerelease: bool,
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    state: String,
    #[serde(default)]
    size: u64,
    digest: Option<String>,
}

#[derive(Serialize)]
pub(crate) struct Update {
    version: String,
    page: String,
    downloadable: bool,
    #[serde(skip)]
    installer: Option<Installer>,
}

pub(crate) struct Installer {
    pub(crate) name: String,
    pub(crate) size: u64,
    digest: String,
    url: Url,
}

pub(crate) async fn check(client: &Client) -> Result<Option<Update>> {
    let response = client
        .get(RELEASES)
        .header(reqwest::header::ACCEPT, "application/vnd.github+json")
        .send()
        .await
        .map_err(|_| anyhow::anyhow!("暂时无法访问更新服务器"))?;
    ensure!(
        response.status().is_success(),
        "暂时无法读取新版本，请稍后再试"
    );
    let bytes = read_limited(response, 3 * 1024 * 1024).await?;
    let releases: Vec<Release> = serde_json::from_slice(&bytes)?;
    Ok(newest(
        releases,
        &Version::parse(VERSION)?,
        platform_assets(),
    ))
}

pub(crate) async fn stage_provider(
    store: Arc<ProviderStore>,
    route: UpdateRoute,
) -> Result<Option<u64>> {
    let Some(url) = ProviderStore::feed_url() else {
        return Ok(None);
    };
    let client = Client::builder()
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(12))
        .user_agent("HongguoTV-Updater")
        .build()?;
    for url in route.urls(&Url::parse(url)?) {
        let attempt = async {
            let response = client
                .get(url)
                .header("Cache-Control", "no-cache")
                .send()
                .await?
                .error_for_status()?;
            let package = read_limited(response, MAX_PACKAGE_BYTES).await?;
            let store = store.clone();
            tokio::task::spawn_blocking(move || store.install(&package)).await?
        }
        .await;
        if attempt.is_ok() {
            return attempt;
        }
    }
    anyhow::bail!("规则更新未成功，请切换下载线路后重试；现有规则继续可用")
}

/// Availability checks always refresh the official channel, independent of playback settings.
/// A failed download, rejected rule or older channel file is not a healthy cached-rule check.
pub(crate) async fn sync_latest_provider(store: Arc<ProviderStore>) -> Result<u64> {
    let feed = ProviderStore::feed_url().context("当前构建没有可用的 GitHub 规则渠道")?;
    let urls = UpdateRoute::Automatic.urls(&Url::parse(feed)?);
    ensure!(!urls.is_empty(), "GitHub 规则渠道地址无效");
    let client = Client::builder()
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(12))
        .user_agent("HongguoTV-Health")
        .build()?;
    sync_latest_provider_from(&client, urls, move |bytes| store.install_latest(&bytes)).await
}

async fn sync_latest_provider_from<F>(client: &Client, urls: Vec<Url>, install: F) -> Result<u64>
where
    F: Fn(Vec<u8>) -> Result<u64> + Clone + Send + 'static,
{
    let mut failure = None;
    for url in urls {
        let attempt = async {
            let response = client
                .get(url)
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .send()
                .await?
                .error_for_status()?;
            let package = read_limited(response, MAX_PACKAGE_BYTES).await?;
            let install = install.clone();
            tokio::task::spawn_blocking(move || install(package)).await?
        }
        .await;
        match attempt {
            Ok(revision) => return Ok(revision),
            Err(error) => failure = Some(error),
        }
    }
    Err(failure.unwrap_or_else(|| anyhow::anyhow!("GitHub 规则渠道没有可用地址")))
        .context("无法同步 GitHub 当前规则，本次可用性检查未开始")
}

fn platform_assets() -> &'static [&'static str] {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("windows", "x86_64") => &["windows-x64-setup.exe"],
        ("macos", "aarch64") => &["macos-arm64.zip", "macos-universal.zip"],
        ("macos", "x86_64") => &["macos-x64.zip", "macos-universal.zip"],
        _ => &[],
    }
}

fn newest(releases: Vec<Release>, current: &Version, suffixes: &[&str]) -> Option<Update> {
    let mut recent = None;
    for release in releases {
        if release.draft || (release.prerelease && current.pre.is_empty()) {
            continue;
        }
        let Some(version) = release
            .tag_name
            .strip_prefix("rust-v")
            .and_then(|tag| Version::parse(tag).ok())
        else {
            continue;
        };
        if &version <= current
            || recent
                .as_ref()
                .is_some_and(|(prior, _, _)| &version <= prior)
        {
            continue;
        }
        if let Some(asset) = suffixes.iter().find_map(|suffix| {
            let name = format!("Hongguo-Rust-{version}-{suffix}");
            release
                .assets
                .iter()
                .find(|asset| asset.state == "uploaded" && asset.name == name)
        }) {
            let installer = installer(asset, &release.tag_name);
            recent = Some((version, release.tag_name, installer));
        }
    }
    recent.map(|(version, tag, installer)| Update {
        version: version.to_string(),
        page: format!("{PROJECT}/releases/tag/{tag}"),
        downloadable: installer.is_some(),
        installer,
    })
}

fn installer(asset: &Asset, tag: &str) -> Option<Installer> {
    let digest = asset.digest.as_deref()?.strip_prefix("sha256:")?;
    if !((1..=MAX_INSTALLER_BYTES).contains(&asset.size)
        && digest.len() == 64
        && digest.bytes().all(|byte| byte.is_ascii_hexdigit()))
    {
        return None;
    }
    Some(Installer {
        name: asset.name.clone(),
        size: asset.size,
        digest: digest.to_ascii_lowercase(),
        url: Url::parse(&format!("{PROJECT}/releases/download/{tag}/{}", asset.name)).ok()?,
    })
}

pub(crate) async fn download(
    metadata_client: &Client,
    version: &str,
    route: UpdateRoute,
) -> Result<(tokio::fs::File, Installer)> {
    let update = check(metadata_client)
        .await?
        .filter(|update| update.version == version)
        .context("更新版本已变化，请重新检查")?;
    let installer = update.installer.context("此安装包请从官方发布页获取")?;
    let client = Client::builder()
        .user_agent("HongguoTV-Updater")
        .https_only(true)
        .connect_timeout(Duration::from_secs(8))
        .read_timeout(Duration::from_secs(15))
        .timeout(Duration::from_secs(300))
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            let url = attempt.url();
            if attempt.previous().len() < 5
                && url.scheme() == "https"
                && url.port().is_none()
                && url.username().is_empty()
                && url.password().is_none()
                && matches!(
                    url.host_str(),
                    Some(
                        "github.com"
                            | "release-assets.githubusercontent.com"
                            | "objects.githubusercontent.com"
                            | "ghfast.top"
                            | "gh-proxy.org"
                    )
                )
            {
                attempt.follow()
            } else {
                attempt.stop()
            }
        }))
        .build()?;
    let mut last_failure = None;
    for url in route.urls(&installer.url) {
        match download_from(&client, url, &installer).await {
            Ok(file) => return Ok((file, installer)),
            Err(error) => last_failure = Some(error),
        }
    }
    Err(last_failure.unwrap_or_else(|| anyhow::anyhow!("更新下载线路暂不可用")))
}

async fn download_from(
    client: &Client,
    url: Url,
    installer: &Installer,
) -> Result<tokio::fs::File> {
    let mut response = client
        .get(url)
        .send()
        .await
        .map_err(|_| anyhow::anyhow!("更新下载线路暂不可用"))?;
    ensure!(response.status().is_success(), "更新下载线路暂不可用");
    ensure!(
        response
            .content_length()
            .is_none_or(|size| size == installer.size),
        "安装包长度异常"
    );
    let mut output = tokio::fs::File::from_std(tempfile::tempfile()?);
    let mut hash = Sha256::new();
    let mut size = 0;
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|_| anyhow::anyhow!("安装包下载中断"))?
    {
        size += chunk.len() as u64;
        ensure!(size <= installer.size, "安装包长度异常");
        hash.update(&chunk);
        output.write_all(&chunk).await?;
    }
    ensure!(
        size == installer.size && format!("{:x}", hash.finalize()) == installer.digest,
        "安装包校验失败"
    );
    output.flush().await?;
    output.rewind().await?;
    Ok(output)
}

pub fn is_local_download(raw: &str, scope: &str) -> bool {
    if !raw
        .strip_prefix(scope)
        .is_some_and(|path| path.starts_with("api/update/download?"))
    {
        return false;
    }
    let Ok(url) = Url::parse(raw) else {
        return false;
    };
    let mut query = url.query_pairs();
    url.fragment().is_none()
        && query
            .next()
            .is_some_and(|(key, value)| key == "version" && Version::parse(&value).is_ok())
        && query.next().is_none()
}

pub fn is_project_url(raw: &str) -> bool {
    if raw == PROJECT {
        return true;
    }
    let prefix = format!("{PROJECT}/releases/tag/rust-v");
    raw.strip_prefix(&prefix)
        .is_some_and(|tag| Version::parse(tag).is_ok())
        && Url::parse(raw).is_ok_and(|url| url.query().is_none() && url.fragment().is_none())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn release(tag: &str, asset: &str, prerelease: bool) -> Release {
        Release {
            tag_name: tag.to_owned(),
            draft: false,
            prerelease,
            assets: vec![Asset {
                name: asset.to_owned(),
                state: "uploaded".to_owned(),
                size: 0,
                digest: None,
            }],
        }
    }

    #[test]
    fn only_offers_newer_published_installers_on_the_same_channel_and_platform() {
        let current = Version::parse("0.4.0").unwrap();
        let releases = vec![
            release("kotlin-v0.16.12", "update.json", false),
            release(
                "rust-v0.6.0-beta.1",
                "Hongguo-Rust-0.6.0-beta.1-windows-x64-setup.exe",
                true,
            ),
            release("rust-v0.5.1", "Hongguo-Rust-0.5.1-macos-arm64.zip", false),
            release(
                "rust-v0.5.0",
                "Hongguo-Rust-0.5.0-windows-x64-setup.exe",
                false,
            ),
        ];
        let update = newest(releases, &current, &["windows-x64-setup.exe"]).unwrap();
        assert_eq!(update.version, "0.5.0");
        assert!(is_project_url(&update.page));
        assert!(!is_project_url(
            "https://github.com/N3urda/hongguoTV/releases/tag/rust-v0.5.0?x=1"
        ));
    }

    #[tokio::test]
    async fn opens_the_temporary_install_file_only_when_the_digest_matches() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let binary = b"fixture";
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = Url::parse(&format!(
            "http://{}/app.zip",
            listener.local_addr().unwrap()
        ))
        .unwrap();
        let mock = tokio::spawn(async move {
            for _ in 0..2 {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut request = Vec::new();
                while !request.ends_with(b"\r\n\r\n") {
                    request.push(socket.read_u8().await.unwrap());
                    assert!(request.len() < 4096);
                }
                socket
                    .write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nfixture",
                    )
                    .await
                    .unwrap();
            }
        });
        let mut asset = release("rust-v0.6.0", "Hongguo-Rust-0.6.0-macos-arm64.zip", false)
            .assets
            .remove(0);
        asset.size = binary.len() as u64;
        asset.digest = Some(format!("sha256:{:x}", Sha256::digest(binary)));
        let mut installer = installer(&asset, "rust-v0.6.0").unwrap();
        let client = Client::builder().no_proxy().build().unwrap();
        let mut output = download_from(&client, url.clone(), &installer)
            .await
            .unwrap();
        let mut data = Vec::new();
        output.read_to_end(&mut data).await.unwrap();
        assert_eq!(data, binary);
        installer.digest = "0".repeat(64);
        assert!(download_from(&client, url, &installer).await.is_err());
        mock.await.unwrap();
    }

    #[test]
    fn validates_local_download_scope_and_version_query() {
        let scope = "http://127.0.0.1:61234/session/";
        assert!(is_local_download(
            &format!("{scope}api/update/download?version=0.6.0%2Bfixture"),
            scope,
        ));
        for path in [
            "api/update/download?version=0.6.0&other=1",
            "api/update/download?version=0.6.0#fragment",
            "api/update/download?redirect=0.6.0",
        ] {
            assert!(!is_local_download(&format!("{scope}{path}"), scope));
        }
    }
    async fn rule_server(replies: Vec<(u16, &'static [u8])>) -> (Url, tokio::task::JoinHandle<()>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = Url::parse(&format!(
            "http://{}/stable.hgp",
            listener.local_addr().unwrap()
        ))
        .unwrap();
        let server = tokio::spawn(async move {
            for (status, body) in replies {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut headers = Vec::new();
                while !headers.ends_with(b"\r\n\r\n") {
                    headers.push(socket.read_u8().await.unwrap());
                    assert!(headers.len() < 8192);
                }
                let headers = String::from_utf8(headers).unwrap().to_ascii_lowercase();
                assert!(headers.contains("cache-control: no-cache, no-store"));
                assert!(headers.contains("pragma: no-cache"));
                socket.write_all(format!("HTTP/1.1 {status} Fixture\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",body.len()).as_bytes()).await.unwrap();
                socket.write_all(body).await.unwrap();
            }
        });
        (url, server)
    }

    #[tokio::test]
    async fn health_sync_downloads_every_run_and_retries_transport_and_validation_failures() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let (url, server) = rule_server(vec![
            (503, b"unavailable"),
            (200, b"rejected"),
            (200, b"current"),
            (200, b"current"),
        ])
        .await;
        let client = Client::builder().no_proxy().build().unwrap();
        let attempts = Arc::new(AtomicUsize::new(0));
        let count = attempts.clone();
        let install = move |bytes: Vec<u8>| -> Result<u64> {
            count.fetch_add(1, Ordering::SeqCst);
            ensure!(bytes == b"current", "signed rule rejected");
            Ok(42)
        };
        assert_eq!(
            sync_latest_provider_from(
                &client,
                vec![url.clone(), url.clone(), url.clone()],
                install.clone()
            )
            .await
            .unwrap(),
            42
        );
        assert_eq!(
            sync_latest_provider_from(&client, vec![url], install)
                .await
                .unwrap(),
            42
        );
        assert_eq!(attempts.load(Ordering::SeqCst), 3);
        server.await.unwrap();
    }

    #[tokio::test]
    async fn health_sync_reports_failure_when_every_current_channel_candidate_is_rejected() {
        let (url, server) = rule_server(vec![(200, b"stale"), (200, b"rejected")]).await;
        let client = Client::builder().no_proxy().build().unwrap();
        let error =
            sync_latest_provider_from(&client, vec![url.clone(), url], |_| -> Result<u64> {
                anyhow::bail!("current signed revision was rejected")
            })
            .await
            .unwrap_err();
        assert!(error.to_string().contains("本次可用性检查未开始"));
        server.await.unwrap();
    }
}
