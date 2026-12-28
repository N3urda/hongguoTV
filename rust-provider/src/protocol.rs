// SPDX-License-Identifier: GPL-3.0-only
use crate::contract::{Failure, Identity};
use flate2::{Compression, write::GzEncoder};
use serde_json::Value;
use std::collections::BTreeMap;
use url::Url;

pub const TAB: &str =
    "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/";
pub const MODEL: &str = "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/";
pub const PRELOAD: &str = "https://reading.snssdk.com/novel/player/video_model/v1/";
pub const ALTERNATE_PRELOAD: &str =
    "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/";
pub const UA: &str = "com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)";
pub const TAB_UA: &str = "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)";

pub fn mobile_query(device: &Identity) -> Vec<(String, String)> {
    [
        ("aid", "8662"),
        ("app_name", "novelread"),
        ("version_code", "74732"),
        ("version_name", "7.4.7.32"),
        ("update_version_code", "74732"),
        ("manifest_version_code", "74732"),
        ("os", "android"),
        ("ssmix", "a"),
        ("channel", "update_64"),
        ("device_platform", "android"),
        ("device_type", "25053RT47C"),
        ("device_brand", "Redmi"),
        ("os_version", "16"),
        ("os_api", "36"),
        ("ac", "wifi"),
        ("language", "zh"),
        ("host_abi", "arm64-v8a"),
        ("iid", &device.install_id),
        ("cdid", &device.cdid),
        ("device_id", &device.device_id),
    ]
    .into_iter()
    .map(|(k, v)| (k.to_owned(), v.to_owned()))
    .collect()
}

pub fn gzip_json(value: &Value) -> Result<Vec<u8>, Failure> {
    use std::io::Write;
    let bytes = serde_json::to_vec(value).map_err(|_| Failure::Preparation)?;
    let mut gzip = GzEncoder::new(Vec::new(), Compression::default());
    gzip.write_all(&bytes).map_err(|_| Failure::Preparation)?;
    gzip.finish().map_err(|_| Failure::Preparation)
}

pub fn playback_query(device: &Identity, now: u64) -> String {
    let mut values = BTreeMap::from([
        ("ac", "wifi"),
        ("channel", "update_64"),
        ("aid", "8662"),
        ("app_name", "novelread"),
        ("version_code", "73532"),
        ("version_name", "7.3.5.32"),
        ("device_platform", "android"),
        ("os", "android"),
        ("ssmix", "a"),
        ("device_type", "25053RT47C"),
        ("device_brand", "Redmi"),
        ("language", "zh"),
        ("os_api", "36"),
        ("os_version", "16"),
        ("manifest_version_code", "73532"),
        ("resolution", "1280*2772"),
        ("dpi", "520"),
        ("update_version_code", "73532"),
        ("device_id", device.device_id.as_str()),
        ("iid", device.install_id.as_str()),
    ]);
    let ticket = now.to_string();
    values.insert("_rticket", &ticket);
    url::form_urlencoded::Serializer::new(String::new())
        .extend_pairs(values)
        .finish()
}
pub fn fallback_url(model: &Value) -> Option<Url> {
    let mut raw = model.get("fallback_api")?.clone();
    if let Value::Array(rows) = raw {
        raw = rows.into_iter().next()?;
    }
    if let Some(text) = raw.as_str()
        && let Ok(decoded) = serde_json::from_str::<Value>(text)
    {
        raw = decoded;
    }
    let text = raw.as_str().or_else(|| raw.get("fallback_api")?.as_str())?;
    let mut url = Url::parse(text).ok()?;
    if !crate::contract::https_url(&url) {
        return None;
    };
    let query: Vec<_> = url
        .query_pairs()
        .filter(|(k, v)| !(k == "stream_type" && v == "audio_encrypt"))
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    url.set_query(None);
    if !query.is_empty() {
        url.query_pairs_mut().extend_pairs(query);
    }
    Some(url)
}

pub fn with_codec_type(endpoint: &Url, codec: &str) -> Url {
    let mut url = endpoint.clone();
    let query: Vec<_> = endpoint
        .query_pairs()
        .filter(|(name, _)| name != "codec_type")
        .collect();
    url.query_pairs_mut()
        .clear()
        .extend_pairs(query)
        .append_pair("codec_type", codec);
    url
}
