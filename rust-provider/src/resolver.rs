// SPDX-License-Identifier: GPL-3.0-only
//! Resolve one step at a time. The app executes each HTTPS request and returns the response.

use serde::{Deserialize, Serialize};
use serde_json::json;
use std::collections::BTreeMap;
use url::Url;

use crate::{
    contract::{
        Decision, Failure, Invocation, MAX_RESPONSE_BYTES, NetworkRequest, Reply, episode_id,
    },
    crypto,
    model::{ModelError, PlaybackModel},
    protocol::{
        ALTERNATE_PRELOAD, MODEL, PRELOAD, TAB, UA, fallback_url, gzip_json, mobile_query,
        playback_query, with_codec_type,
    },
    v5::Signer,
};

#[derive(Clone, Copy, Deserialize, PartialEq, Serialize)]
enum Route {
    Primary,
    Tab,
    Alternate,
    Single,
}

#[derive(Deserialize, Serialize)]
struct Phase {
    route: Route,
    vod: Option<Vod>,
}

#[derive(Deserialize, Serialize)]
struct Vod {
    url: Url,
    codec: Option<u8>,
}

pub fn resolve(call: &Invocation) -> Decision {
    resolve_from(call, true)
}

pub fn resolve_from(call: &Invocation, mobile: bool) -> Decision {
    run(call, mobile).unwrap_or_else(|error| Decision::Failed { error })
}

fn run(call: &Invocation, mobile: bool) -> Result<Decision, Failure> {
    if !episode_id(&call.input.episode)
        || !episode_id(&call.input.identity.device_id)
        || !episode_id(&call.input.identity.install_id)
        || call.input.identity.cdid.len() > 64
    {
        return Err(Failure::Preparation);
    }
    let Some(reply) = &call.input.response else {
        return request(
            call,
            if mobile {
                Route::Primary
            } else {
                Route::Single
            },
            None,
        );
    };
    if reply.retry_after {
        return Err(Failure::RetryLater);
    }
    if !(200..300).contains(&reply.status) {
        return Err(Failure::Http(reply.status));
    }
    if reply.body.len() > MAX_RESPONSE_BYTES {
        return Err(Failure::ResponseTooLarge);
    }
    let phase: Phase =
        serde_json::from_str(&reply.continuation).map_err(|_| Failure::Preparation)?;
    if reply.body.iter().all(u8::is_ascii_whitespace) {
        if phase.route == Route::Primary && phase.vod.is_none() && !call.input.primary_only {
            return request(call, Route::Tab, None);
        }
        return Err(Failure::Empty);
    }
    let episode = &call.input.episode;
    let result = if let Some(vod) = phase.vod {
        match decode_vod(reply) {
            Err(ModelError::NoPlayableSource) if vod.codec == Some(1) => {
                return request(
                    call,
                    phase.route,
                    Some(Vod {
                        codec: Some(3),
                        ..vod
                    }),
                );
            }
            result => result,
        }
    } else if phase.route == Route::Tab {
        PlaybackModel::decode_tab_response(&reply.body, episode)
    } else {
        let model = PlaybackModel::single_model(&reply.body, episode).map_err(Failure::Model)?;
        let result = PlaybackModel::from_value(&model);
        if matches!(
            result,
            Err(ModelError::NoPlayableSource | ModelError::InvalidResponse)
        ) && let Some(url) = fallback_url(&model)
        {
            let codec = (phase.route != Route::Single).then_some(1);
            return request(call, phase.route, Some(Vod { url, codec }));
        }
        result
    };
    match result {
        Ok(model) => Ok(Decision::Ready {
            episode: episode.clone(),
            variants: model.into_variants(),
        }),
        Err(ModelError::NoPlayableSource) if !call.input.primary_only => match phase.route {
            Route::Primary => request(call, Route::Single, None),
            Route::Tab => request(call, Route::Alternate, None),
            _ => Err(Failure::Model(ModelError::NoPlayableSource)),
        },
        Err(error) => Err(Failure::Model(error)),
    }
}

fn decode_vod(reply: &Reply) -> Result<PlaybackModel, ModelError> {
    let root: serde_json::Value =
        serde_json::from_slice(&reply.body).map_err(|_| ModelError::InvalidResponse)?;
    crate::model::check_status(&root)?;
    PlaybackModel::from_value(
        root.pointer("/video_info/data")
            .ok_or(ModelError::InvalidResponse)?,
    )
}

fn request(call: &Invocation, route: Route, vod: Option<Vod>) -> Result<Decision, Failure> {
    let (url, headers, body) = if let Some(vod) = &vod {
        let url = match vod.codec {
            Some(codec) => with_codec_type(&vod.url, &codec.to_string()),
            None => vod.url.clone(),
        };
        (
            url,
            BTreeMap::from([("accept".into(), "application/json".into())]),
            None,
        )
    } else {
        model_request(call, route)?
    };
    let continuation =
        serde_json::to_string(&Phase { route, vod }).map_err(|_| Failure::Preparation)?;
    Ok(Decision::Request {
        request: NetworkRequest {
            url,
            headers,
            body,
            continuation,
        },
    })
}

type RequestParts = (Url, BTreeMap<String, String>, Option<Vec<u8>>);

fn model_request(call: &Invocation, route: Route) -> Result<RequestParts, Failure> {
    let device = &call.input.identity;
    let episode = call.input.episode.as_str();
    let now = call.now_ms;
    let mut headers = BTreeMap::from([
        ("accept".into(), "application/json".into()),
        ("user-agent".into(), UA.into()),
    ]);
    if route == Route::Single {
        let query = playback_query(device, now);
        let payload = format!(
            "{{\"biz_param\":{{\"need_all_video_definition\":true,\"video_platform\":3}},\"content_type\":1,\"video_id\":\"{episode}\"}}"
        );
        let body = payload.into_bytes();
        headers.extend([
            (
                "content-type".into(),
                "application/json; charset=utf-8".into(),
            ),
            ("sdk-version".into(), "2".into()),
            ("x-xs-from-web".into(), "0".into()),
        ]);
        headers.extend(crypto::headers(
            &query,
            Some(&body),
            &device.device_id,
            now,
            call.entropy[..11].try_into().unwrap(),
        ));
        return Ok((url_with_query(MODEL, &query)?, headers, Some(body)));
    }

    let mut values = mobile_query(device);
    let body = if route == Route::Tab {
        values.extend(
            [
                ("video_id", episode),
                ("video_id_type", "0"),
                ("device_level", "1"),
                ("need_all_video_definition", "1"),
                ("need_mp4_align", "0"),
                ("use_os_player", "0"),
                ("video_platform", "1024"),
                ("source", "0"),
                ("from_video_id", ""),
            ]
            .map(|(key, value)| (key.into(), value.into())),
        );
        headers.insert("accept".into(), "application/json; charset=utf-8".into());
        headers.insert("user-agent".into(), crate::protocol::TAB_UA.into());
        headers.insert("accept-language".into(), "zh-CN,zh;q=0.9".into());
        None
    } else {
        let payload = json!({
            "video_id": episode, "video_id_type": 0, "device_level": 4,
            "need_all_video_definition": true, "need_mp4_align": false,
            "use_os_player": false, "video_platform": 1024,
            "source": 4, "from_video_id": ""
        });
        headers.extend([
            (
                "content-type".into(),
                "application/json; charset=utf-8".into(),
            ),
            ("content-encoding".into(), "gzip".into()),
        ]);
        Some(gzip_json(&payload)?)
    };
    let signer = Signer::from_seed(call.started_ms, call.signer_seed);
    let (query, signed) = signer
        .sign_with_entropy(
            &values,
            body.as_deref().unwrap_or_default(),
            now,
            &call.entropy,
        )
        .map_err(|_| Failure::Preparation)?;
    headers.extend(signed);
    if body.is_none() {
        headers.remove("x-ss-stub");
    }
    let endpoint = match route {
        Route::Tab => TAB,
        Route::Alternate => ALTERNATE_PRELOAD,
        _ => PRELOAD,
    };
    Ok((url_with_query(endpoint, &query)?, headers, body))
}

fn url_with_query(endpoint: &str, query: &str) -> Result<Url, Failure> {
    let mut url = Url::parse(endpoint).map_err(|_| Failure::Preparation)?;
    url.set_query(Some(query));
    Ok(url)
}
