// SPDX-License-Identifier: GPL-3.0-only
use std::path::Path;

use ed25519_dalek::{Signer, SigningKey};
use hongguo_provider::{
    contract::{Identity, Reply},
    model::ModelError,
};

use super::*;

fn fixture_key() -> SigningKey {
    SigningKey::from_bytes(&[61; 32])
}

fn signed_package(wasm: &[u8], revision: u64, abi: u32) -> Vec<u8> {
    let mut package = [
        PACKAGE_MAGIC.as_slice(),
        &abi.to_le_bytes(),
        &revision.to_le_bytes(),
        wasm,
    ]
    .concat();
    let signature = fixture_key().sign(&package);
    package.extend_from_slice(&signature.to_bytes());
    package
}

fn trivial_module(revision: u32) -> Vec<u8> {
    wat::parse_str(format!(
        r#"(module
            (memory (export "memory") 1)
            (func (export "provider_abi") (result i32) i32.const {revision})
            (func (export "provider_alloc") (param i32) (result i32) i32.const 32)
            (func (export "provider_step") (param i32 i32) (result i64) unreachable)
            (func (export "provider_register") (param i32 i32) (result i64) unreachable)
        )"#
    ))
    .unwrap()
}

#[test]
fn refuses_tampering_wrong_signer_and_incompatible_abi_before_changing_disk() {
    let path = tempfile::tempdir().unwrap();
    let key = fixture_key().verifying_key();
    let store = ProviderStore::new(path.path(), key);
    let good = signed_package(&trivial_module(ABI), 3, ABI);
    assert_eq!(store.install(&good).unwrap(), Some(3));

    let mut tampered = good.clone();
    tampered[HEADER_BYTES + 12] ^= 1;
    assert!(store.install(&tampered).is_err());
    let unknown = ProviderStore::new(
        path.path(),
        SigningKey::from_bytes(&[62; 32]).verifying_key(),
    );
    assert!(unknown.install(&good).is_err());
    assert!(
        store
            .install(&signed_package(&trivial_module(ABI), 4, ABI + 1))
            .is_err()
    );
    assert!(
        store
            .install(&signed_package(&trivial_module(ABI + 1), 4, ABI))
            .is_err()
    );
    assert_eq!(
        ProviderStore::new(path.path(), key)
            .active()
            .unwrap()
            .revision(),
        3
    );
}

#[test]
fn hot_activation_pins_live_calls_and_rolls_back_without_accepting_a_replay() {
    let path = tempfile::tempdir().unwrap();
    let key = fixture_key().verifying_key();
    let store = ProviderStore::new(path.path(), key);
    assert!(store.active().is_none());
    let wasm = trivial_module(ABI);
    assert_eq!(
        store.install(&signed_package(&wasm, 8, ABI)).unwrap(),
        Some(8)
    );
    assert_eq!(store.active().unwrap().revision(), 8);

    let original = ProviderStore::new(path.path(), key);
    let active = original.active().unwrap();
    let lease = original.acquire().unwrap();
    let update = signed_package(&wasm, 9, ABI);
    assert_eq!(original.install(&update).unwrap(), Some(9));
    assert_eq!(original.active().unwrap().revision(), 9);
    assert_eq!(active.revision(), 8);
    assert_eq!(original.by_revision(lease).unwrap().revision(), 8);
    original.release(lease);

    let restarted = ProviderStore::new(path.path(), key);
    let broken = restarted.active().unwrap();
    assert_eq!(broken.revision(), 9);
    assert!(broken.step(input("321", None)).is_err());
    restarted.reject(&broken);
    assert_eq!(restarted.active().unwrap().revision(), 8);
    assert!(restarted.by_revision(9).is_none());
    assert_eq!(restarted.install(&update).unwrap(), None);

    let next_restart = ProviderStore::new(path.path(), key);
    assert_eq!(next_restart.active().unwrap().revision(), 8);
}

fn input(episode: &str, response: Option<Reply>) -> ResolveInput {
    ResolveInput {
        episode: episode.into(),
        identity: Identity {
            device_id: "123".into(),
            install_id: "456".into(),
            cdid: "testing".into(),
        },
        primary_only: false,
        response,
    }
}

fn request(decision: Decision) -> NetworkRequest {
    let Decision::Request { request } = decision else {
        panic!("expected a request")
    };
    request
}

fn reply(request: NetworkRequest, body: &[u8]) -> Option<Reply> {
    Some(Reply {
        continuation: request.continuation,
        status: 200,
        retry_after: false,
        body: body.to_vec(),
    })
}

#[test]
#[ignore = "build rust-provider for wasm32-unknown-unknown first"]
fn compiled_wasm_signs_requests_and_resolves_a_model_without_network_access() {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../rust-provider/target/wasm32-unknown-unknown/release/hongguo_provider.wasm");
    let wasm = std::fs::read(path).unwrap();
    let provider = Provider::open(
        &signed_package(&wasm, 1, ABI),
        &fixture_key().verifying_key(),
    )
    .unwrap();

    let primary = request(provider.step(input("321", None)).unwrap());
    assert_eq!(primary.url.domain(), Some("reading.snssdk.com"));
    assert!(
        primary
            .body
            .as_ref()
            .is_some_and(|body| body.starts_with(&[0x1f, 0x8b]))
    );
    assert!(primary.headers.contains_key("x-medusa"));
    let tab = request(provider.step(input("321", reply(primary, b""))).unwrap());
    assert_eq!(
        tab.url.path(),
        "/reading/bookapi/video_tab/multi_video_model/v1/"
    );
    assert!(tab.body.is_none());

    let fixture = br#"{"code":0,"data":{"video_model_data":{"321":{"video_model":{"video_list":[{"main_url":"https://media.example/episode.mp4","codec_type":"h264","vwidth":720,"vheight":1280}]}}}}}"#;
    let Decision::Ready { episode, variants } =
        provider.step(input("321", reply(tab, fixture))).unwrap()
    else {
        panic!("expected a playable model")
    };
    assert_eq!(episode, "321");
    assert_eq!(variants.len(), 1);
    assert_eq!(variants[0].quality, 720);
    let tab = request(
        provider
            .step(input(
                "322",
                reply(request(provider.step(input("322", None)).unwrap()), b""),
            ))
            .unwrap(),
    );
    assert!(matches!(
        provider.step(input("322", reply(tab, fixture))).unwrap(),
        Decision::Failed {
            error: Failure::Model(ModelError::EpisodeMissing)
        }
    ));
}

#[test]
#[ignore = "build rust-provider for wasm32-unknown-unknown first"]
fn compiled_wasm_registers_anonymous_device_and_rejects_invalid_response() {
    let wasm = std::fs::read(
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../rust-provider/target/wasm32-unknown-unknown/release/hongguo_provider.wasm"),
    )
    .unwrap();
    let provider = Provider::open(
        &signed_package(&wasm, 42, ABI),
        &fixture_key().verifying_key(),
    )
    .unwrap();
    let RegistrationDecision::Request { request } =
        provider.register(RegistrationInput::default()).unwrap()
    else {
        panic!("registration request expected");
    };
    assert_eq!(request.url.path(), "/service/2/device_register/");
    let body = request.body.as_ref().unwrap();
    assert!(body.starts_with(&[0x74, 0x63, 0x05, 0x10, 0, 0]));
    assert_eq!(request.headers["x-ss-stub"].len(), 32);
    assert!(!request.headers.contains_key("cookie"));
    let decision = provider
        .register(RegistrationInput {
            context: Default::default(),
            response: reply(request, br#"{"device_id_str":"123","install_id":456}"#),
        })
        .unwrap();
    let RegistrationDecision::Ready {
        device_id,
        install_id,
    } = decision
    else {
        panic!("registered identity expected");
    };
    assert_eq!(device_id, "123");
    assert_eq!(install_id, "456");
    let RegistrationDecision::Request { request } =
        provider.register(RegistrationInput::default()).unwrap()
    else {
        panic!();
    };
    assert!(matches!(
        provider
            .register(RegistrationInput {
                context: Default::default(),
                response: reply(request, br#"{"device_id":0,"install_id":456}"#)
            })
            .unwrap(),
        RegistrationDecision::Failed { .. }
    ));
}

#[test]
fn registration_sandbox_forbids_credentials_foreign_hosts_and_oversized_payload() {
    let registration = || NetworkRequest {
        url: "https://log5-applog-lf.fqnovel.com/service/2/device_register/"
            .parse()
            .unwrap(),
        headers: Default::default(),
        body: Some(vec![1]),
        continuation: "register".into(),
    };
    let mut request = registration();
    request.url = "https://example.org/service/2/device_register/"
        .parse()
        .unwrap();
    assert!(validate_registration_decision(&RegistrationDecision::Request { request }).is_err());
    let mut request = registration();
    request
        .headers
        .insert("cookie".into(), "sessionid=secret".into());
    assert!(validate_registration_decision(&RegistrationDecision::Request { request }).is_err());
    let mut request = registration();
    request.body = Some(vec![0; 65537]);
    assert!(validate_registration_decision(&RegistrationDecision::Request { request }).is_err());
}

#[test]
fn wasm_without_registration_export_is_rejected_before_install() {
    let path = tempfile::tempdir().unwrap();
    let store = ProviderStore::new(path.path(), fixture_key().verifying_key());
    let wasm = wat::parse_str(format!(
        r#"(module
        (memory (export "memory") 1)
        (func (export "provider_abi") (result i32) i32.const {ABI})
        (func (export "provider_alloc") (param i32) (result i32) i32.const 32)
        (func (export "provider_step") (param i32 i32) (result i64) unreachable))"#
    ))
    .unwrap();
    assert!(store.install(&signed_package(&wasm, 99, ABI)).is_err());
    assert_eq!(store.status().unwrap().highest_revision, 0);
}

#[test]
fn pinned_android_acquisition_survives_pruning_across_two_hot_updates() {
    let path = tempfile::tempdir().unwrap();
    let store = ProviderStore::new(path.path(), fixture_key().verifying_key());
    let wasm = trivial_module(ABI);
    store.install(&signed_package(&wasm, 1, ABI)).unwrap();
    store.install(&signed_package(&wasm, 2, ABI)).unwrap();
    let lease = store.acquire().unwrap();
    assert_eq!(lease, 2);
    store.install(&signed_package(&wasm, 3, ABI)).unwrap();
    assert_eq!(store.active().unwrap().revision(), 3);
    assert!(store.by_revision(2).is_some());
    store.release(lease);
    store.active();
    assert!(store.by_revision(2).is_none());
}

#[test]
fn latest_channel_requires_exact_accepted_highwater_package() {
    let path = tempfile::tempdir().unwrap();
    let store = ProviderStore::new(path.path(), fixture_key().verifying_key());
    let wasm = trivial_module(ABI);
    let first = signed_package(&wasm, 1, ABI);
    let latest = signed_package(&wasm, 2, ABI);
    assert_eq!(store.install_latest(&first).unwrap(), 1);
    assert_eq!(store.install_latest(&latest).unwrap(), 2);
    assert_eq!(store.install_latest(&latest).unwrap(), 2); // Same accepted file is current.
    assert!(store.install_latest(&first).is_err());
    let mut tampered = latest.clone();
    tampered[HEADER_BYTES + 8] ^= 1;
    assert!(store.install_latest(&tampered).is_err());
    let changed = wat::parse_str(format!(
        r#"(module
        (memory (export "memory") 2)
        (func (export "provider_abi") (result i32) i32.const {ABI})
        (func (export "provider_alloc") (param i32) (result i32) i32.const 32)
        (func (export "provider_step") (param i32 i32) (result i64) unreachable)
        (func (export "provider_register") (param i32 i32) (result i64) unreachable))"#
    ))
    .unwrap();
    assert!(
        store
            .install_latest(&signed_package(&changed, 2, ABI))
            .is_err()
    );
    assert_eq!(store.active().unwrap().revision(), 2);
    store.reject(&store.active().unwrap());
    assert_eq!(store.active().unwrap().revision(), 1);
    assert!(store.install_latest(&latest).is_err()); // Rejected channel cannot mean healthy fallback.
    assert!(store.install_latest(&first).is_err()); // Older fallback also cannot be called latest.
    assert_eq!(store.install(&latest).unwrap(), None); // Playback staging semantics are preserved.
}

#[test]
fn latest_channel_cannot_succeed_with_only_builtin_fallback_after_rejection() {
    let path = tempfile::tempdir().unwrap();
    let store = ProviderStore::new(path.path(), fixture_key().verifying_key());
    let package = signed_package(&trivial_module(ABI), 8, ABI);
    store.install_latest(&package).unwrap();
    store.reject(&store.active().unwrap());
    assert!(store.active().is_none());
    assert!(store.install_latest(&package).is_err());
}

#[test]
fn manual_rollback_survives_restart_without_accepting_replays_or_losing_leases() {
    let path = tempfile::tempdir().unwrap();
    let open = || ProviderStore::new(path.path(), fixture_key().verifying_key());
    let store = open();
    let wasm = trivial_module(ABI);
    let package = |v| signed_package(&wasm, v, ABI);
    store.install(&package(1)).unwrap();
    store.install(&package(2)).unwrap();
    let lease = store.acquire().unwrap();
    assert!(store.select(Some(99)).is_err());
    store.select(Some(1)).unwrap();
    assert_eq!(open().active().unwrap().revision(), 1);
    assert_eq!(store.install(&package(3)).unwrap(), None);
    assert_eq!(store.status().unwrap().highest_revision, 2);
    store.select(Some(0)).unwrap();
    assert!(open().active().is_none());
    assert!(store.by_revision(lease).is_some());
    store.release(lease);
    store.select(None).unwrap();
    assert_eq!(store.active().unwrap().revision(), 2);
    assert_eq!(store.install(&package(1)).unwrap(), None);
    std::fs::write(path.path().join("provider-1.hgp"), b"invalid").unwrap();
    assert!(store.select(Some(1)).is_err());
    assert_eq!(store.active().unwrap().revision(), 2);
    assert_eq!(store.install(&package(3)).unwrap(), Some(3));
}
