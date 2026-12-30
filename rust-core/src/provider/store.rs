// SPDX-License-Identifier: GPL-3.0-only

use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

use anyhow::{Context, Result, ensure};
use ed25519_dalek::VerifyingKey;
use serde::{Deserialize, Serialize};

use super::{MAX_PACKAGE_BYTES, Provider, verify_package};

#[derive(Default, Serialize, Deserialize)]
struct State {
    highest: u64,
    current: Option<u64>,
    previous: Option<u64>,
    #[serde(default)]
    verified: Option<u64>,
    // None follows the channel, zero selects built-in, otherwise a retained signed revision.
    #[serde(default)]
    selected: Option<u64>,
}

/// Both platforms load updates for new acquisitions; existing Arc/JNI leases keep their module.
pub struct ProviderStore {
    root: PathBuf,
    key: VerifyingKey,
    loaded: Mutex<Vec<Arc<Provider>>>,
    pinned: Mutex<Vec<Arc<Provider>>>,
}

impl ProviderStore {
    fn public_key() -> &'static str {
        option_env!("HONGGUO_PROVIDER_PUBLIC_KEY")
            .unwrap_or(include_str!("../../provider-public-key.txt"))
            .trim()
    }

    pub fn enabled() -> bool {
        !Self::public_key().is_empty()
    }

    /// A static HTTPS channel carries a signed package and no identity or playback data.
    pub fn feed_url() -> Option<&'static str> {
        let feed = option_env!("HONGGUO_PROVIDER_FEED_URL").unwrap_or(
            "https://raw.githubusercontent.com/N3urda/hongguoTV/provider-updates/stable.hgp",
        );
        let url = url::Url::parse(feed).ok()?;
        (Self::enabled()
            && hongguo_provider::contract::https_url(&url)
            && url.domain() == Some("raw.githubusercontent.com")
            && url.port().is_none()
            && url.query().is_none()
            && url.fragment().is_none()
            && url.path().starts_with("/N3urda/hongguoTV/")
            && url.path().ends_with(".hgp"))
        .then_some(feed)
    }

    pub fn configured(root: &Path) -> Result<Option<Self>> {
        let hex = Self::public_key();
        if hex.is_empty() {
            return Ok(None);
        }
        ensure!(
            hex.len() == 64 && hex.is_ascii(),
            "取流插件发布公钥格式无效"
        );
        let mut bytes = [0; 32];
        for (index, byte) in bytes.iter_mut().enumerate() {
            *byte = u8::from_str_radix(&hex[index * 2..index * 2 + 2], 16)
                .context("取流插件发布公钥格式无效")?;
        }
        Ok(Some(Self::new(root, VerifyingKey::from_bytes(&bytes)?)))
    }

    pub fn new(root: &Path, key: VerifyingKey) -> Self {
        Self {
            root: root.to_owned(),
            key,
            loaded: Mutex::new(Vec::new()),
            pinned: Mutex::new(Vec::new()),
        }
    }

    pub fn install_file(&self, path: &Path) -> Result<Option<u64>> {
        self.install(&read_limited(path, MAX_PACKAGE_BYTES)?)
    }

    /// Check authenticity and compatibility before staging a revision. The signed
    /// revision increases even when the last update was rolled back.
    pub fn install(&self, package: &[u8]) -> Result<Option<u64>> {
        let (revision, _) = verify_package(package, &self.key)?;
        let _lock = self.lock()?;
        let mut state = self.state()?;
        if state.selected.is_some() || revision <= state.highest {
            return Ok(None);
        }
        Provider::open(package, &self.key)?;
        let previous = [state.verified, state.previous, state.current]
            .into_iter()
            .flatten()
            .find(|candidate| self.valid_package(*candidate));
        // Publish the state last. If power is lost first, the old state remains valid.
        self.write(&self.artifact(revision), package)?;
        state.highest = revision;
        state.current = Some(revision);
        state.previous = previous;
        state.verified = state
            .verified
            .filter(|revision| Some(*revision) == previous);
        self.save_state(&state)?;
        self.prune(&state);
        Ok(Some(revision))
    }

    /// Health checks must test the exact current-channel package, never a cached rollback.
    /// Ordinary playback may continue with older rules; this stricter path fails closed.
    pub fn install_latest(&self, package: &[u8]) -> Result<u64> {
        let (revision, _) = verify_package(package, &self.key)?;
        self.install(package)?;
        {
            let _lock = self.lock()?;
            let state = self.state()?;
            ensure!(
                revision == state.highest,
                "GitHub 规则版本早于本机已见版本，无法确认当前最新规则"
            );
            ensure!(
                state.current == Some(revision),
                "GitHub 当前规则已被拒绝或回退，不能使用旧规则代替检查"
            );
            ensure!(
                read_limited(&self.artifact(revision), MAX_PACKAGE_BYTES)? == package,
                "GitHub 规则复用了已发布版本号但内容不同，请发布递增版本"
            );
        }
        let active = self.active().context("GitHub 当前规则无法启用")?;
        ensure!(
            active.revision() == revision,
            "检查准备期间规则发生变化或回退，请重新检查"
        );
        Ok(revision)
    }

    pub fn active(&self) -> Option<Arc<Provider>> {
        self.refresh().ok()?;
        let state = self.state().ok()?;
        self.loaded
            .lock()
            .ok()?
            .iter()
            .find(|entry| {
                entry.available()
                    && [state.current, state.previous].contains(&Some(entry.revision()))
                    && state.selected.is_none_or(|v| v == entry.revision())
            })
            .cloned()
    }

    pub fn by_revision(&self, revision: u64) -> Option<Arc<Provider>> {
        self.loaded
            .lock()
            .ok()?
            .iter()
            .find(|entry| entry.revision() == revision && entry.available())
            .cloned()
    }

    /// Android performs multiple JNI calls for one acquisition; hold its module until release.
    pub fn acquire(&self) -> Option<u64> {
        let provider = self.active()?;
        let revision = provider.revision();
        self.pinned.lock().ok()?.push(provider);
        Some(revision)
    }

    pub fn release(&self, revision: u64) {
        if let Ok(mut pins) = self.pinned.lock()
            && let Some(index) = pins.iter().position(|p| p.revision() == revision)
        {
            pins.swap_remove(index);
        }
    }

    /// Explicit selection never changes the anti-replay high water or invalidates leases.
    pub fn select(&self, revision: Option<u64>) -> Result<()> {
        let _lock = self.lock()?;
        let mut state = self.state()?;
        if let Some(v) = revision.filter(|v| *v != 0) {
            ensure!(state.previous == Some(v), "此版本不再可回滚");
            let bytes = read_limited(&self.artifact(v), MAX_PACKAGE_BYTES)?;
            ensure!(
                Provider::open(&bytes, &self.key)?.revision() == v,
                "规则版本不匹配"
            );
        }
        state.selected = revision;
        self.save_state(&state)
    }

    pub fn status(&self) -> Result<ProviderStatus> {
        let active_revision = self.active().map(|p| p.revision());
        if !self.root.exists() {
            return Ok(ProviderStatus {
                enabled: true,
                active_revision,
                staged_revision: None,
                previous_revision: None,
                highest_revision: 0,
                selected_revision: None,
            });
        }
        let _lock = self.lock()?;
        let state = self.state()?;
        Ok(ProviderStatus {
            enabled: true,
            active_revision,
            staged_revision: state.current.filter(|v| Some(*v) != active_revision),
            previous_revision: state.previous,
            highest_revision: state.highest,
            selected_revision: state.selected,
        })
    }

    pub fn mark_resolved(&self, provider: &Provider) {
        if !provider.mark_resolved() {
            return;
        }
        let _ = self.record_success(provider.revision());
    }

    fn record_success(&self, revision: u64) -> Result<()> {
        let _lock = self.lock()?;
        let mut state = self.state()?;
        if state.current == Some(revision) && state.verified != Some(revision) {
            state.verified = Some(revision);
            self.save_state(&state)?;
        }
        Ok(())
    }

    pub fn reject(&self, provider: &Provider) {
        if provider.disable() {
            // If persistence fails, the current process still stops using the rejected module.
            let _ = self.record_rejection(provider.revision());
        }
    }

    fn refresh(&self) -> Result<()> {
        if !self.root.exists() {
            return Ok(());
        }
        let _lock = self.lock()?;
        let state = self.state()?;
        let revisions: Vec<_> = [state.current, state.previous]
            .into_iter()
            .flatten()
            .collect();
        let mut cache = self
            .loaded
            .lock()
            .map_err(|_| anyhow::anyhow!("规则缓存不可用"))?;
        for revision in &revisions {
            if cache.iter().any(|p| p.revision() == *revision) {
                continue;
            }
            if let Ok(bytes) = read_limited(&self.artifact(*revision), MAX_PACKAGE_BYTES)
                && let Ok(provider) = Provider::open(&bytes, &self.key)
                && provider.revision() == *revision
            {
                cache.push(Arc::new(provider));
            }
        }
        cache.retain(|p| revisions.contains(&p.revision()) || Arc::strong_count(p) > 1);
        cache.sort_by_key(|p| {
            revisions
                .iter()
                .position(|r| *r == p.revision())
                .unwrap_or(usize::MAX)
        });
        Ok(())
    }

    fn valid_package(&self, revision: u64) -> bool {
        read_limited(&self.artifact(revision), MAX_PACKAGE_BYTES).is_ok_and(|bytes| {
            verify_package(&bytes, &self.key).is_ok_and(|(version, _)| revision == version)
        })
    }

    fn record_rejection(&self, revision: u64) -> Result<()> {
        let _lock = self.lock()?;
        let mut state = self.state()?;
        if state.current == Some(revision) {
            state.current = state.previous.take();
        } else if state.previous == Some(revision) {
            state.previous = None;
        } else {
            return Ok(());
        }
        if state.selected == Some(revision) {
            state.selected = Some(0);
        }
        if state.verified == Some(revision) {
            state.verified = None;
        }
        self.save_state(&state)?;
        // The high-water revision stays in the state. Removing the file cannot permit a downgrade.
        self.prune(&state);
        Ok(())
    }

    fn prune(&self, state: &State) {
        let Ok(entries) = self.root.read_dir() else {
            return;
        };
        for entry in entries.flatten() {
            let name = entry.file_name();
            let revision = name
                .to_str()
                .and_then(|name| name.strip_prefix("provider-"))
                .and_then(|name| name.strip_suffix(".hgp"))
                .and_then(|revision| revision.parse::<u64>().ok());
            if let Some(revision) = revision
                && state.current != Some(revision)
                && state.previous != Some(revision)
            {
                let _ = fs::remove_file(entry.path());
            }
        }
    }

    fn lock(&self) -> Result<File> {
        fs::create_dir_all(&self.root)?;
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(self.root.join("state.lock"))?;
        #[cfg(not(target_os = "android"))]
        file.lock()?;
        #[cfg(target_os = "android")]
        {
            // std::fs::File::lock returns Unsupported on Android. Bionic supports flock.
            use rustix::{
                fs::{FlockOperation, flock},
                io::Errno,
            };
            loop {
                match flock(&file, FlockOperation::LockExclusive) {
                    Err(Errno::INTR) => continue,
                    result => {
                        result?;
                        break;
                    }
                }
            }
        }
        Ok(file)
    }

    fn artifact(&self, revision: u64) -> PathBuf {
        self.root.join(format!("provider-{revision}.hgp"))
    }

    fn state(&self) -> Result<State> {
        match read_limited(&self.root.join("state.json"), 4096) {
            Ok(bytes) => {
                let state: State = serde_json::from_slice(&bytes)?;
                ensure!(
                    [state.current, state.previous, state.verified]
                        .into_iter()
                        .flatten()
                        .all(|n| n <= state.highest && n > 0)
                );
                Ok(state)
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(State::default()),
            Err(error) => Err(error.into()),
        }
    }

    fn save_state(&self, state: &State) -> Result<()> {
        self.write(&self.root.join("state.json"), &serde_json::to_vec(state)?)
    }

    fn write(&self, path: &Path, bytes: &[u8]) -> Result<()> {
        let mut temp = tempfile::NamedTempFile::new_in(&self.root)?;
        temp.write_all(bytes)?;
        temp.as_file().sync_all()?;
        temp.persist(path)?;
        #[cfg(unix)]
        File::open(&self.root)?.sync_all()?;
        Ok(())
    }
}

pub(super) fn read_limited(path: &Path, maximum: usize) -> std::io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    File::open(path)?
        .take(maximum as u64 + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() > maximum {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "取流插件文件过大",
        ));
    }
    Ok(bytes)
}

#[derive(Serialize)]
pub struct ProviderStatus {
    pub enabled: bool,
    pub active_revision: Option<u64>,
    pub staged_revision: Option<u64>,
    pub previous_revision: Option<u64>,
    pub highest_revision: u64,
    pub selected_revision: Option<u64>,
}
