// SPDX-License-Identifier: GPL-3.0-only

use std::{path::PathBuf, sync::OnceLock};

use hongguo_provider::contract::{Decision, MAX_INPUT_BYTES, ResolveInput};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JString},
    sys::{jboolean, jbyteArray, jlong, jstring},
};

use crate::provider::{MAX_PACKAGE_BYTES, ProviderStore};

fn store(env: &mut JNIEnv<'_>, directory: &JString<'_>) -> Option<&'static ProviderStore> {
    static PROVIDERS: OnceLock<Option<(PathBuf, ProviderStore)>> = OnceLock::new();
    let path = env.get_string(directory).ok()?.to_str().ok()?.to_owned();
    let path = PathBuf::from(path);
    let (directory, store) = PROVIDERS
        .get_or_init(|| {
            ProviderStore::configured(&path)
                .ok()
                .flatten()
                .map(|store| (path.clone(), store))
        })
        .as_ref()?;
    (directory == &path).then_some(store)
}

fn bounded_bytes(env: &JNIEnv<'_>, array: &JByteArray<'_>, maximum: usize) -> Option<Vec<u8>> {
    let size = env.get_array_length(array).ok()?;
    if size <= 0 || size as usize > maximum {
        return None;
    }
    env.convert_byte_array(array).ok()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderEnabled(
    _env: JNIEnv<'_>,
    _this: JObject<'_>,
) -> jboolean {
    ProviderStore::enabled().into()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderFeed(
    env: JNIEnv<'_>,
    _this: JObject<'_>,
) -> jstring {
    ProviderStore::feed_url()
        .and_then(|url| env.new_string(url).ok())
        .map_or(std::ptr::null_mut(), JString::into_raw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderRevision(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
) -> jlong {
    store(&mut env, &directory)
        .and_then(ProviderStore::active)
        .map_or(0, |provider| provider.revision() as jlong)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderStatus(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
) -> jstring {
    store(&mut env, &directory)
        .and_then(|store| store.status().ok())
        .and_then(|status| serde_json::to_string(&status).ok())
        .and_then(|json| env.new_string(json).ok())
        .map_or(std::ptr::null_mut(), JString::into_raw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeSelectProvider(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
) -> jboolean {
    store(&mut env, &directory)
        .is_some_and(|store| revision >= -1 && store.select(u64::try_from(revision).ok()).is_ok())
        .into()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeStageProvider(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    package: JByteArray<'_>,
) -> jlong {
    let Some(store) = store(&mut env, &directory) else {
        return -1;
    };
    let Some(bytes) = bounded_bytes(&env, &package, MAX_PACKAGE_BYTES) else {
        return -1;
    };
    match store.install(&bytes) {
        Ok(Some(revision)) => revision as jlong,
        Ok(None) => 0,
        Err(_) => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderStep(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
    payload: JByteArray<'_>,
) -> jbyteArray {
    let null = std::ptr::null_mut();
    let Some(store) = store(&mut env, &directory) else {
        return null;
    };
    let Some(provider) = store.by_revision(revision as u64) else {
        return null;
    };
    let Some(input) = bounded_bytes(&env, &payload, MAX_INPUT_BYTES)
        .and_then(|bytes| serde_json::from_slice::<ResolveInput>(&bytes).ok())
    else {
        return null;
    };
    let Ok(result) = provider.step(input) else {
        store.reject(&provider);
        return null;
    };
    if matches!(result, Decision::Ready { .. }) {
        store.mark_resolved(&provider);
    }
    serde_json::to_vec(&result)
        .ok()
        .and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map_or(null, JByteArray::into_raw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeRejectProvider(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
) {
    if let Some(store) = store(&mut env, &directory)
        && let Some(provider) = store.by_revision(revision as u64)
    {
        store.reject(&provider);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderAcquire(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
) -> jlong {
    store(&mut env, &directory)
        .and_then(ProviderStore::acquire)
        .map_or(0, |v| v as jlong)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderRelease(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
) {
    if let Some(store) = store(&mut env, &directory) {
        store.release(revision as u64);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderRegisterStep(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
    payload: JByteArray<'_>,
) -> jbyteArray {
    let null = std::ptr::null_mut();
    let Some(store) = store(&mut env, &directory) else {
        return null;
    };
    let Some(provider) = store.by_revision(revision as u64) else {
        return null;
    };
    let Some(input) = bounded_bytes(&env, &payload, MAX_INPUT_BYTES).and_then(|bytes| {
        serde_json::from_slice::<hongguo_provider::contract::RegistrationInput>(&bytes).ok()
    }) else {
        return null;
    };
    let Ok(result) = provider.register(input) else {
        store.reject(&provider);
        return null;
    };
    serde_json::to_vec(&result)
        .ok()
        .and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map_or(null, JByteArray::into_raw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_hongguotv_core_RustPlaybackCore_nativeProviderRegistrationEpoch(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    directory: JString<'_>,
    revision: jlong,
) -> jlong {
    store(&mut env, &directory)
        .and_then(|store| {
            if revision > 0 {
                store.by_revision(revision as u64)
            } else {
                store.active()
            }
        })
        .map_or(
            hongguo_provider::contract::REGISTRATION_EPOCH as jlong,
            |p| p.registration_epoch() as jlong,
        )
}
