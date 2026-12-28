// SPDX-License-Identifier: GPL-3.0-only
//! Runs a signed playback provider without exposing network, credentials or files to Wasm.

mod store;
pub use store::ProviderStore;

use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result, ensure};
use ed25519_dalek::{Signature, VerifyingKey};
use hongguo_provider::contract::{
    ABI, Decision, Failure, Invocation, MAX_INPUT_BYTES, MAX_OUTPUT_BYTES, MAX_RESPONSE_BYTES,
    NetworkRequest, RegistrationDecision, RegistrationInput, RegistrationInvocation, ResolveInput,
    episode_id, https_url,
};
use rand::{RngCore, rngs::OsRng};
use wasmi::{
    Config, EnforcedLimits, Engine, Linker, Module, Store, StoreLimits, StoreLimitsBuilder,
};

pub use hongguo_provider::contract::{MAX_REQUESTS, Reply};

const PACKAGE_MAGIC: &[u8; 8] = b"HGPWASM1";
const HEADER_BYTES: usize = 20;
const SIGNATURE_BYTES: usize = 64;
pub const MAX_PACKAGE_BYTES: usize = 2 * 1024 * 1024;
const FUEL: u64 = 90_000_000;
const MAX_CONTINUATION_BYTES: usize = 16 * 1024;

pub struct Provider {
    revision: u64,
    registration_epoch: u64,
    module: Module,
    seed: [u8; 18],
    started_ms: u64,
    disabled: AtomicBool,
    resolved: AtomicBool,
}

impl Provider {
    fn open(package: &[u8], key: &VerifyingKey) -> Result<Self> {
        let (revision, wasm) = verify_package(package, key)?;
        let mut config = Config::default();
        config
            .consume_fuel(true)
            .enforced_limits(EnforcedLimits::strict());
        let engine = Engine::new(&config);
        let module = Module::new(&engine, wasm).context("取流插件不是兼容的 Wasm")?;
        ensure!(
            module.imports().next().is_none(),
            "取流插件包含未授权的宿主调用"
        );
        let mut seed = [0; 18];
        OsRng
            .try_fill_bytes(&mut seed)
            .map_err(|_| anyhow::anyhow!("无法初始化取流插件"))?;
        let mut provider = Self {
            revision,
            registration_epoch: 1, // ABI 2 packages predating this metadata used registration epoch 1.
            module,
            seed,
            started_ms: unix_millis(),
            disabled: AtomicBool::new(false),
            resolved: AtomicBool::new(false),
        };
        let (mut store, instance) = provider.instance()?;
        instance
            .get_memory(&store, "memory")
            .context("取流插件缺少内存")?;
        instance.get_typed_func::<u32, u32>(&store, "provider_alloc")?;
        instance.get_typed_func::<(u32, u32), u64>(&store, "provider_step")?;
        instance.get_typed_func::<(u32, u32), u64>(&store, "provider_register")?;
        if instance
            .get_func(&store, "provider_registration_epoch")
            .is_some()
        {
            let epoch = instance
                .get_typed_func::<(), u64>(&store, "provider_registration_epoch")?
                .call(&mut store, ())?;
            ensure!(
                (1..=i64::MAX as u64).contains(&epoch),
                "注册规则身份版本无效"
            );
            provider.registration_epoch = epoch;
        }
        Ok(provider)
    }

    pub fn registration_epoch(&self) -> u64 {
        self.registration_epoch
    }

    pub fn revision(&self) -> u64 {
        self.revision
    }

    pub fn available(&self) -> bool {
        !self.disabled.load(Ordering::Acquire)
    }

    /// Returns true only for the first failure in this process.
    pub fn disable(&self) -> bool {
        !self.disabled.swap(true, Ordering::AcqRel)
    }

    fn mark_resolved(&self) -> bool {
        !self.resolved.swap(true, Ordering::AcqRel)
    }

    pub fn step(&self, input: ResolveInput) -> Result<Decision> {
        ensure!(
            self.available()
                && episode_id(&input.episode)
                && input.response.as_ref().is_none_or(|reply| {
                    reply.body.len() <= MAX_RESPONSE_BYTES
                        && reply.continuation.len() <= MAX_CONTINUATION_BYTES
                }),
            "取流插件调用无效"
        );
        let mut entropy = [0; 24];
        OsRng
            .try_fill_bytes(&mut entropy)
            .map_err(|_| anyhow::anyhow!("无法调用取流插件"))?;
        let call = Invocation {
            input,
            now_ms: unix_millis(),
            started_ms: self.started_ms,
            signer_seed: self.seed,
            entropy,
        };
        let encoded = serde_json::to_vec(&call)?;
        ensure!(encoded.len() <= MAX_INPUT_BYTES, "取流插件输入过大");

        let decision = self.invoke("provider_step", &encoded)?;
        validate_decision(&decision, &call.input.episode)?;
        Ok(decision)
    }

    pub fn register(&self, input: RegistrationInput) -> Result<RegistrationDecision> {
        ensure!(
            self.available()
                && input.context.len() <= 32
                && input
                    .context
                    .iter()
                    .all(|(k, v)| k.len() <= 64 && v.len() <= 512)
                && input
                    .response
                    .as_ref()
                    .is_none_or(|r| r.body.len() <= MAX_RESPONSE_BYTES
                        && r.continuation.len() <= MAX_CONTINUATION_BYTES),
            "注册规则调用无效"
        );
        let mut entropy = [0; 32];
        OsRng
            .try_fill_bytes(&mut entropy)
            .map_err(|_| anyhow::anyhow!("无法调用注册规则"))?;
        let call = RegistrationInvocation {
            input,
            now_ms: unix_millis(),
            entropy,
        };
        let decision = self.invoke("provider_register", &serde_json::to_vec(&call)?)?;
        validate_registration_decision(&decision)?;
        Ok(decision)
    }

    fn invoke<T: serde::de::DeserializeOwned>(&self, entry: &str, encoded: &[u8]) -> Result<T> {
        ensure!(encoded.len() <= MAX_INPUT_BYTES, "规则输入过大");
        let (mut store, instance) = self.instance()?;
        let memory = instance
            .get_memory(&store, "memory")
            .context("规则缺少内存")?;
        let allocate = instance.get_typed_func::<u32, u32>(&store, "provider_alloc")?;
        let resolve = instance.get_typed_func::<(u32, u32), u64>(&store, entry)?;
        let length = encoded.len() as u32;
        let address = allocate.call(&mut store, length)?;
        ensure!(address != 0, "规则无法分配输入内存");
        memory.write(&mut store, address as usize, encoded)?;
        let result = resolve.call(&mut store, (address, length))?;
        let start = (result >> 32) as usize;
        let length = result as u32 as usize;
        ensure!(
            start > 0 && (1..=MAX_OUTPUT_BYTES).contains(&length),
            "规则输出大小异常"
        );
        let mut output = vec![0; length];
        memory.read(&store, start, &mut output)?;
        serde_json::from_slice(&output).map_err(|_| anyhow::anyhow!("规则输出格式异常"))
    }

    fn instance(&self) -> Result<(Store<StoreLimits>, wasmi::Instance)> {
        let engine = self.module.engine();
        let limits = StoreLimitsBuilder::new()
            .memory_size(48 * 1024 * 1024)
            .table_elements(4096)
            .memories(1)
            .instances(1)
            .tables(1)
            .trap_on_grow_failure(true)
            .build();
        let mut store = Store::new(engine, limits);
        store.limiter(|limits| limits);
        store.set_fuel(FUEL)?;
        let instance = Linker::new(engine).instantiate_and_start(&mut store, &self.module)?;
        let abi = instance.get_typed_func::<(), u32>(&store, "provider_abi")?;
        ensure!(abi.call(&mut store, ())? == ABI, "取流插件接口版本不匹配");
        Ok((store, instance))
    }
}

fn verify_package<'a>(package: &'a [u8], key: &VerifyingKey) -> Result<(u64, &'a [u8])> {
    ensure!(
        (HEADER_BYTES + 8 + SIGNATURE_BYTES..=MAX_PACKAGE_BYTES).contains(&package.len())
            && package.starts_with(PACKAGE_MAGIC),
        "取流插件包格式异常"
    );
    let (signed, signature) = package.split_at(package.len() - SIGNATURE_BYTES);
    key.verify_strict(signed, &Signature::from_slice(signature)?)
        .map_err(|_| anyhow::anyhow!("取流插件签名无效"))?;
    let abi = u32::from_le_bytes(signed[8..12].try_into()?);
    let revision = u64::from_le_bytes(signed[12..20].try_into()?);
    ensure!(
        abi == ABI && (1..=i64::MAX as u64).contains(&revision),
        "取流插件版本不兼容"
    );
    Ok((revision, &signed[HEADER_BYTES..]))
}

fn unix_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn validate_decision(decision: &Decision, episode: &str) -> Result<()> {
    match decision {
        Decision::Request { request } => validate_request(request),
        Decision::Ready {
            episode: resolved,
            variants,
        } => {
            ensure!(
                resolved == episode
                    && (1..=128).contains(&variants.len())
                    && variants.iter().all(|row| {
                        row.codec.len() <= 128
                            && row
                                .width
                                .into_iter()
                                .chain(row.height)
                                .all(|n| n <= i32::MAX as u32)
                            && media_url(&row.url)
                            && row.backup_url.as_ref().is_none_or(media_url)
                    }),
                "取流插件返回了无效播放信息"
            );
            Ok(())
        }
        Decision::Failed {
            error: Failure::Preparation,
        } => anyhow::bail!("取流插件无法准备请求"),
        Decision::Failed { .. } => Ok(()),
    }
}

fn media_url(url: &url::Url) -> bool {
    https_url(url) && url.as_str().len() <= 8192
}

fn domain_matches(domain: &str, suffix: &str) -> bool {
    domain == suffix
        || domain
            .strip_suffix(suffix)
            .is_some_and(|prefix| prefix.ends_with('.'))
}

fn validate_request(request: &NetworkRequest) -> Result<()> {
    let url = &request.url;
    ensure!(
        media_url(url)
            && url.port().is_none()
            && !request.continuation.is_empty()
            && request.continuation.len() <= MAX_CONTINUATION_BYTES,
        "取流插件请求地址或状态无效"
    );
    let domain = url.domain().context("取流插件请求缺少域名")?;
    let model = domain_matches(domain, "fqnovel.com") || domain == "reading.snssdk.com";
    if !model
        || !(url.path().starts_with("/novel/player/")
            || url.path().starts_with("/reading/bookapi/video_tab/"))
    {
        // Compatibility requests can carry their own CDN query, but never a model header or body.
        let compatible = [
            "fqnovel.com",
            "snssdk.com",
            "douyinvod.com",
            "byteimg.com",
            "bytecdn.cn",
            "volcvod.com",
            "vodf.net",
        ]
        .iter()
        .any(|host| domain_matches(domain, host));
        ensure!(
            compatible
                && request.body.is_none()
                && request.headers.keys().all(|key| key == "accept"),
            "取流插件请求超出允许范围"
        );
    } else {
        ensure!(
            request
                .body
                .as_ref()
                .is_none_or(|body| body.len() <= 64 * 1024)
                && request.headers.keys().all(|key| matches!(
                    key.as_str(),
                    "accept"
                        | "accept-language"
                        | "content-type"
                        | "content-encoding"
                        | "user-agent"
                        | "sdk-version"
                        | "x-xs-from-web"
                        | "x-argus"
                        | "x-gorgon"
                        | "x-helios"
                        | "x-khronos"
                        | "x-ladon"
                        | "x-medusa"
                        | "x-ss-req-ticket"
                        | "x-ss-stub"
                )),
            "取流插件请求包含未允许的请求头或正文"
        );
    }
    ensure!(
        request
            .headers
            .values()
            .all(|value| value.len() <= 8192 && value.bytes().all(|b| (0x20..=0x7e).contains(&b))),
        "取流插件请求头格式异常"
    );
    Ok(())
}

#[cfg(test)]
mod tests;

fn validate_registration_decision(decision: &RegistrationDecision) -> Result<()> {
    match decision {
        RegistrationDecision::Ready {
            device_id,
            install_id,
        } => {
            ensure!(
                (episode_id(device_id) && device_id.bytes().any(|b| b != b'0'))
                    && (episode_id(install_id) && install_id.bytes().any(|b| b != b'0')),
                "注册规则返回无效身份"
            );
        }
        RegistrationDecision::Request { request } => {
            let url = &request.url;
            ensure!(
                media_url(url)
                    && url.port().is_none()
                    && url
                        .domain()
                        .is_some_and(|d| domain_matches(d, "fqnovel.com") || d == "is.snssdk.com")
                    && url.path() == "/service/2/device_register/"
                    && !request.continuation.is_empty()
                    && request.continuation.len() <= MAX_CONTINUATION_BYTES
                    && request
                        .body
                        .as_ref()
                        .is_some_and(|b| !b.is_empty() && b.len() <= 64 * 1024)
                    && request.headers.keys().all(|k| matches!(
                        k.as_str(),
                        "user-agent"
                            | "content-type"
                            | "log-encode-type"
                            | "x-ss-dp"
                            | "x-ss-req-ticket"
                            | "x-vc-bdturing-sdk-version"
                            | "lc"
                            | "sdk-version"
                            | "passport-sdk-version"
                            | "x-neptune"
                            | "x-ss-stub"
                    ))
                    && request
                        .headers
                        .values()
                        .all(|v| v.len() <= 8192 && v.bytes().all(|b| (0x20..=0x7e).contains(&b))),
                "注册规则请求超出允许范围"
            );
        }
        RegistrationDecision::Failed {
            error: Failure::Preparation,
        } => anyhow::bail!("注册规则无法准备请求"),
        RegistrationDecision::Failed { .. } => {}
    }
    Ok(())
}
