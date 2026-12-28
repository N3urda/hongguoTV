// SPDX-License-Identifier: GPL-3.0-only
#![recursion_limit = "256"]

pub mod contract;
pub mod model;

#[cfg(feature = "registered")]
pub mod crypto;
#[cfg(feature = "registered")]
pub mod v5;

#[cfg(feature = "registered")]
pub mod protocol;
#[cfg(any(feature = "guest", feature = "native"))]
pub mod resolver;
#[cfg(all(feature = "guest", target_arch = "wasm32"))]
mod wasm;

#[cfg(feature = "registered")]
pub mod registration;
