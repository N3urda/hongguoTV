// SPDX-License-Identifier: GPL-3.0-only
use crate::contract::{ABI, Invocation, MAX_INPUT_BYTES, MAX_OUTPUT_BYTES};

#[unsafe(no_mangle)]
extern "C" fn provider_abi() -> u32 {
    ABI
}

#[unsafe(no_mangle)]
extern "C" fn provider_alloc(size: usize) -> *mut u8 {
    if size == 0 || size > MAX_INPUT_BYTES {
        return std::ptr::null_mut();
    }
    // The host discards the entire instance after a single invocation.
    Box::leak(vec![0u8; size].into_boxed_slice()).as_mut_ptr()
}

#[unsafe(no_mangle)]
extern "C" fn provider_step(input: *const u8, size: usize) -> u64 {
    if input.is_null() || size == 0 || size > MAX_INPUT_BYTES {
        return 0;
    }
    // The host passes back the address and length returned by provider_alloc.
    let bytes = unsafe { std::slice::from_raw_parts(input, size) };
    let Ok(invocation) = serde_json::from_slice::<Invocation>(bytes) else {
        return 0;
    };
    let Ok(output) = serde_json::to_vec(&crate::resolver::resolve(&invocation)) else {
        return 0;
    };
    if output.is_empty() || output.len() > MAX_OUTPUT_BYTES {
        return 0;
    }
    let output = Box::leak(output.into_boxed_slice());
    ((output.as_mut_ptr() as u64) << 32) | output.len() as u64
}

#[unsafe(no_mangle)]
extern "C" fn provider_register(input: *const u8, size: usize) -> u64 {
    if input.is_null() || size == 0 || size > MAX_INPUT_BYTES {
        return 0;
    }
    let bytes = unsafe { std::slice::from_raw_parts(input, size) };
    let Ok(invocation) = serde_json::from_slice::<crate::contract::RegistrationInvocation>(bytes)
    else {
        return 0;
    };
    let Ok(output) = serde_json::to_vec(&crate::registration::register(&invocation)) else {
        return 0;
    };
    if output.is_empty() || output.len() > MAX_OUTPUT_BYTES {
        return 0;
    }
    let output = Box::leak(output.into_boxed_slice());
    ((output.as_mut_ptr() as u64) << 32) | output.len() as u64
}

#[unsafe(no_mangle)]
extern "C" fn provider_registration_epoch() -> u64 {
    crate::contract::REGISTRATION_EPOCH
}
