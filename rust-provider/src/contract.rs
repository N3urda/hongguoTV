// SPDX-License-Identifier: GPL-3.0-only
//! Stable input/output for a playback provider. The guest has no host imports.

use std::collections::BTreeMap;

use base64::{Engine, engine::general_purpose::STANDARD};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use url::Url;

use crate::model::{ModelError, PlaybackVariant};

pub const ABI: u32 = 2;
/// Bump only when changed registration rules require a new anonymous identity.
pub const REGISTRATION_EPOCH: u64 = 1;
pub const MAX_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
pub const MAX_INPUT_BYTES: usize = 3 * 1024 * 1024;
pub const MAX_OUTPUT_BYTES: usize = 1024 * 1024;
pub const MAX_REQUESTS: usize = 8;

#[derive(Serialize, Deserialize)]
pub struct ResolveInput {
    pub episode: String,
    pub identity: Identity,
    pub primary_only: bool,
    pub response: Option<Reply>,
}

#[derive(Serialize, Deserialize)]
pub struct Identity {
    pub device_id: String,
    pub install_id: String,
    pub cdid: String,
}

#[derive(Serialize, Deserialize)]
pub struct Invocation {
    pub input: ResolveInput,
    pub now_ms: u64,
    pub started_ms: u64,
    pub signer_seed: [u8; 18],
    pub entropy: [u8; 24],
}

#[derive(Serialize, Deserialize)]
pub struct Reply {
    pub continuation: String,
    pub status: u16,
    pub retry_after: bool,
    #[serde(with = "base64_bytes")]
    pub body: Vec<u8>,
}

#[derive(Serialize, Deserialize)]
pub struct NetworkRequest {
    pub url: Url,
    pub headers: BTreeMap<String, String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "base64_bytes::optional"
    )]
    pub body: Option<Vec<u8>>,
    pub continuation: String,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum Decision {
    Request {
        request: NetworkRequest,
    },
    Ready {
        episode: String,
        variants: Vec<PlaybackVariant>,
    },
    Failed {
        error: Failure,
    },
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "reason", content = "detail", rename_all = "snake_case")]
pub enum Failure {
    Empty,
    RetryLater,
    Http(u16),
    ResponseTooLarge,
    Model(ModelError),
    Preparation,
}

mod base64_bytes {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &[u8], output: S) -> Result<S::Ok, S::Error> {
        output.serialize_str(&STANDARD.encode(bytes))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(input: D) -> Result<Vec<u8>, D::Error> {
        decode(String::deserialize(input)?)
    }

    fn decode<E: serde::de::Error>(input: String) -> Result<Vec<u8>, E> {
        STANDARD.decode(input).map_err(E::custom)
    }

    pub mod optional {
        use super::*;

        pub fn serialize<S: Serializer>(
            bytes: &Option<Vec<u8>>,
            output: S,
        ) -> Result<S::Ok, S::Error> {
            bytes
                .as_deref()
                .map(|b| STANDARD.encode(b))
                .serialize(output)
        }

        pub fn deserialize<'de, D: Deserializer<'de>>(
            input: D,
        ) -> Result<Option<Vec<u8>>, D::Error> {
            Option::<String>::deserialize(input)?
                .map(decode)
                .transpose()
        }
    }
}

pub fn https_url(url: &Url) -> bool {
    url.scheme() == "https"
        && url.host().is_some()
        && url.username().is_empty()
        && url.password().is_none()
        && url.fragment().is_none()
}

pub fn episode_id(value: &str) -> bool {
    !value.is_empty() && value.len() <= 30 && value.bytes().all(|b| b.is_ascii_digit())
}

#[derive(Default, Serialize, Deserialize)]
pub struct RegistrationInput {
    #[serde(default)]
    pub context: BTreeMap<String, String>,
    pub response: Option<Reply>,
}

#[derive(Serialize, Deserialize)]
pub struct RegistrationInvocation {
    pub input: RegistrationInput,
    pub now_ms: u64,
    pub entropy: [u8; 32],
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum RegistrationDecision {
    Request {
        request: NetworkRequest,
    },
    Ready {
        device_id: String,
        install_id: String,
    },
    Failed {
        error: Failure,
    },
}
