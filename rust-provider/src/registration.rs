// SPDX-License-Identifier: GPL-3.0-only
//! Registration protocol lives in the signed guest, alongside playback resolution.
use crate::{
    contract::*,
    crypto,
    protocol::{UA, gzip_json},
};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

pub const REGISTER: &str = "https://log5-applog-lf.fqnovel.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1";

pub fn register(call: &RegistrationInvocation) -> RegistrationDecision {
    match prepare(call) {
        Ok(result) => result,
        Err(error) => RegistrationDecision::Failed { error },
    }
}
fn prepare(call: &RegistrationInvocation) -> Result<RegistrationDecision, Failure> {
    if let Some(reply) = &call.input.response {
        if reply.continuation != "register-v1" {
            return Err(Failure::Preparation);
        }
        if reply.retry_after {
            return Err(Failure::RetryLater);
        }
        if !(200..300).contains(&reply.status) {
            return Err(Failure::Http(reply.status));
        }
        if reply.body.len() > MAX_RESPONSE_BYTES {
            return Err(Failure::ResponseTooLarge);
        }
        if reply.body.iter().all(u8::is_ascii_whitespace) {
            return Err(Failure::Empty);
        }
        let value = serde_json::from_slice(&reply.body)
            .map_err(|_| Failure::Model(crate::model::ModelError::InvalidResponse))?;
        let (device_id, install_id) = parse_device(&value)?;
        return Ok(RegistrationDecision::Ready {
            device_id,
            install_id,
        });
    }
    let body = crypto::tt_encrypt(&gzip_json(&payload(call))?, &call.entropy);
    let headers = [
        ("user-agent", UA.to_owned()),
        ("content-type", "application/octet-stream;tt-data=a".into()),
        ("log-encode-type", "gzip".into()),
        ("x-ss-dp", "8662".into()),
        ("x-ss-req-ticket", call.now_ms.to_string()),
        ("x-vc-bdturing-sdk-version", "4.0.3.cn".into()),
        ("lc", "101".into()),
        ("sdk-version", "2".into()),
        ("passport-sdk-version", "5051452".into()),
        ("x-neptune", "-8|50:51:59:30:40:47:49:39".into()),
        (
            "x-ss-stub",
            crypto::hex_string(&crypto::md5(&body)).to_uppercase(),
        ),
    ]
    .into_iter()
    .map(|(k, v)| (k.to_owned(), v))
    .collect();
    Ok(RegistrationDecision::Request {
        request: NetworkRequest {
            url: REGISTER.parse().map_err(|_| Failure::Preparation)?,
            headers,
            body: Some(body),
            continuation: "register-v1".into(),
        },
    })
}
pub fn parse_device(value: &Value) -> Result<(String, String), Failure> {
    crate::model::check_status(value).map_err(Failure::Model)?;
    let id = |name: &str| {
        let value = value
            .get(format!("{name}_str"))
            .filter(|v| v.as_str().is_some_and(|s| !s.is_empty()))
            .or_else(|| value.get(name));
        let text = match value {
            Some(Value::String(s)) => s.clone(),
            Some(Value::Number(n)) => n.to_string(),
            _ => String::new(),
        };
        if valid_device_id(&text) {
            Ok(text)
        } else {
            Err(Failure::Model(crate::model::ModelError::InvalidResponse))
        }
    };
    Ok((id("device_id")?, id("install_id")?))
}
pub fn valid_device_id(value: &str) -> bool {
    episode_id(value) && value.bytes().any(|b| b != b'0')
}
fn identifier(entropy: &[u8; 32], label: &str) -> String {
    let mut hash = Sha256::new();
    hash.update(entropy);
    hash.update(label.as_bytes());
    let mut bytes: [u8; 16] = hash.finalize()[..16].try_into().expect("sha256 length");
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let hex = crypto::hex_string(&bytes);
    format!(
        "{}-{}-{}-{}-{}",
        &hex[..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..]
    )
}
pub fn payload(call: &RegistrationInvocation) -> Value {
    let now = call.now_ms;
    let mut payload = json!({"magic_tag":"ss_app_log","_gen_time":now,"header":{
        "display_name":"红果免费短剧","update_version_code":73932,"manifest_version_code":73932,
        "app_version_minor":"7.3.9.32","aid":8662,"channel":"update_64","package":"com.phoenix.read",
        "app_version":"7.3.9.32","version_code":73932,"sdk_version":"3.7.0-rc.34-fanqie-xiaoshuo",
        "sdk_target_version":29,"git_hash":"3a88f4e","os":"Android","os_version":"16","os_api":36,
        "device_model":"25053RT47C","device_brand":"Redmi","device_manufacturer":"Redmi","cpu_abi":"arm64-v8a",
        "release_build":"b5e187f","density_dpi":520,"display_density":"mdpi","resolution":"1280x2772",
        "language":"zh","timezone":8,"access":"wifi","not_request_sender":0,"carrier":"CHINA MOBILE",
        "mcc_mnc":"46000","rom":"eng.root.20231116.160340","rom_version":"W528JS release-keys",
        "cdid":identifier(&call.entropy, "cdid"),"sig_hash":"56a962410c494bbaf0b58dba20cae56f",
        "openudid":identifier(&call.entropy, "open").replace("-", "")[..16],"clientudid":identifier(&call.entropy, "client"),
        "ipv6_list":[],"region":"CN","tz_name":"Asia/Shanghai","tz_offset":28800,"sim_region":"cn",
        "sim_serial_number":[],"oaid_may_support":false,"req_id":identifier(&call.entropy, "request"),"device_platform":"android",
        "custom":{"account_region_src":"fallback","host_bit":64,"account_region":"cn","dragon_device_type":"phone"},
        "pre_installed_channel":"","apk_first_install_time":now,"is_system_app":0,"sdk_flavor":"china","guest_mode":0
    }});
    let header = payload["header"].as_object_mut().expect("header object");
    for (input, output) in [
        ("channel", "channel"),
        ("os_version", "os_version"),
        ("device_type", "device_model"),
        ("device_brand", "device_brand"),
        ("host_abi", "cpu_abi"),
        ("rom_version", "rom_version"),
    ] {
        if let Some(value) = call.input.context.get(input).filter(|v| !v.is_empty()) {
            header.insert(output.into(), Value::String(value.clone()));
        }
    }
    for (input, output) in [("os_api", "os_api"), ("dpi", "density_dpi")] {
        if let Some(value) = call
            .input
            .context
            .get(input)
            .and_then(|v| v.parse::<u32>().ok())
        {
            header.insert(output.into(), json!(value));
        }
    }
    if let Some(value) = call.input.context.get("resolution") {
        header.insert("resolution".into(), Value::String(value.replace('*', "x")));
    }
    if let Some(value) = call.input.context.get("dragon_device_type") {
        header["custom"]["dragon_device_type"] = Value::String(value.clone());
    }
    payload
}
