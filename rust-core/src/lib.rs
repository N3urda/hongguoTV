// SPDX-License-Identifier: GPL-3.0-only
#![recursion_limit = "256"]
use std::cmp::Reverse;

pub mod range;

#[cfg(feature = "catalog-rules")]
mod catalog_rules;

#[cfg(feature = "catalog-rules")]
pub mod update_routes;

#[cfg(feature = "catalog-rules")]
pub fn valid_id(value: &str) -> bool {
    !value.is_empty() && value.len() <= 30 && value.bytes().all(|b| b.is_ascii_digit())
}

#[cfg(feature = "models")]
pub use hongguo_provider::model;

#[cfg(feature = "web")]
pub mod source;
#[cfg(feature = "web")]
pub mod web;

#[cfg(feature = "android-jni")]
mod android_jni;

#[cfg(feature = "android-jni")]
mod android_provider;

#[cfg(feature = "provider-host")]
pub mod provider;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct ResumeTarget {
    pub index: usize,
    pub position: i64,
}

/// Episode IDs are resolved by the caller against the current playable list.
pub fn resume_target(
    count: usize,
    matched: Option<usize>,
    position: i64,
    completed: bool,
) -> Option<ResumeTarget> {
    let last = count.checked_sub(1)?;
    let Some(index) = matched.filter(|index| *index <= last) else {
        return Some(ResumeTarget {
            index: 0,
            position: 0,
        });
    };
    Some(if completed {
        ResumeTarget {
            index: (index + 1).min(last),
            position: 0,
        }
    } else {
        ResumeTarget {
            index,
            position: position.max(0),
        }
    })
}

#[derive(Clone, Copy)]
pub struct Rendition {
    pub quality: i32,
    pub avc: bool,
    pub supported: bool,
}

/// Capabilities supplied by Media3 for one decoder candidate.
#[derive(Clone, Copy, Default)]
pub struct VideoDecoder {
    pub software_only: bool,
    pub supports_format: bool,
    pub hardware_accelerated: bool,
    pub supports_compatible_hardware: bool,
}

/// Prefer supported hardware, then compatible hardware, with system software last.
/// An absent software decoder never permits an unsupported format to reach a driver.
pub fn video_decoder_order(decoders: &[VideoDecoder]) -> Vec<usize> {
    let mut supported = Vec::new();
    let mut compatible = Vec::new();
    let mut software = Vec::new();
    for (index, decoder) in decoders.iter().enumerate() {
        if decoder.software_only {
            software.push(index);
        } else if decoder.supports_format {
            supported.push(index);
        } else if decoder.supports_compatible_hardware {
            compatible.push(index);
        }
    }
    supported.sort_by_key(|&index| !decoders[index].hardware_accelerated);
    supported.extend(compatible);
    supported.extend(software);
    supported
}

/// Use compatible tiers when possible, keep the first input on ties, and use the lowest
/// positive tier when every reported quality exceeds the requested maximum.
pub fn select_rendition(rows: &[Rendition], maximum: i32) -> Option<usize> {
    let has_supported = rows.iter().any(|row| row.supported);
    rows.iter()
        .enumerate()
        .filter(|(_, row)| row.supported || !has_supported)
        .max_by_key(|(index, row)| {
            let quality = i64::from(row.quality);
            let priority = if row.quality <= 0 {
                (1, quality, row.avc)
            } else if row.quality <= maximum {
                (2, quality, row.avc)
            } else {
                (0, -quality, !row.avc)
            };
            (priority, Reverse(*index))
        })
        .map(|(index, _)| index)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resume_uses_saved_episode_and_advances_within_current_list() {
        assert_eq!(resume_target(0, Some(0), 100, true), None);
        let first = Some(ResumeTarget {
            index: 0,
            position: 0,
        });
        assert_eq!(resume_target(2, Some(2), 100, false), first);
        assert_eq!(resume_target(2, None, 100, false), first);
        assert_eq!(resume_target(2, Some(0), -1, false), first);
        assert_eq!(
            resume_target(2, Some(0), 150, false),
            Some(ResumeTarget {
                index: 0,
                position: 150
            })
        );
        let last = Some(ResumeTarget {
            index: 1,
            position: 0,
        });
        assert_eq!(resume_target(2, Some(0), 150, true), last);
        assert_eq!(resume_target(2, Some(1), 150, true), last);
    }

    #[test]
    fn quality_matches_android_compatibility_and_stable_tie_breaks() {
        let rows = [
            Rendition {
                quality: 1080,
                avc: false,
                supported: false,
            },
            Rendition {
                quality: 720,
                avc: false,
                supported: true,
            },
            Rendition {
                quality: 720,
                avc: true,
                supported: true,
            },
            Rendition {
                quality: 720,
                avc: true,
                supported: true,
            },
        ];
        assert_eq!(select_rendition(&rows, 1080), Some(2));
        assert_eq!(select_rendition(&rows, 480), Some(1));
        assert_eq!(select_rendition(&rows[..1], 480), Some(0));
        assert_eq!(select_rendition(&[], 480), None);
        let automatic = Rendition {
            quality: 0,
            avc: false,
            supported: true,
        };
        assert_eq!(select_rendition(&[rows[0], automatic], 1080), Some(1));
    }

    #[test]
    fn prefers_supported_hardware_then_compatible_hardware_and_system_software() {
        let rows = [
            VideoDecoder::default(),
            VideoDecoder {
                software_only: true,
                ..VideoDecoder::default()
            },
            VideoDecoder {
                supports_format: true,
                ..VideoDecoder::default()
            },
            VideoDecoder {
                supports_format: true,
                hardware_accelerated: true,
                ..VideoDecoder::default()
            },
            VideoDecoder {
                supports_compatible_hardware: true,
                hardware_accelerated: true,
                ..VideoDecoder::default()
            },
            VideoDecoder {
                software_only: true,
                supports_format: true,
                ..VideoDecoder::default()
            },
        ];
        assert_eq!(video_decoder_order(&rows), [3, 2, 4, 1, 5]);
        assert!(video_decoder_order(&rows[..1]).is_empty());
        assert_eq!(video_decoder_order(&rows[2..4]), [1, 0]);
    }
}

#[cfg(feature = "registered")]
mod cenc;
#[cfg(all(test, feature = "registered"))]
use hongguo_provider::crypto;
#[cfg(feature = "registered")]
pub mod registered;

#[cfg(feature = "registered")]
pub mod social;

#[cfg(feature = "registered")]
use hongguo_provider::v5;
