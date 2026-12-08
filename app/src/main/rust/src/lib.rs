//! splendor_rust — Rust vision layer.
//!
//! Phase 0 (piece 2): chain proof only. ONE hello JNI function, never called
//! at runtime — it exists so the build chain (cargo -> staticlib -> .so) can
//! be proven end to end. Zero behaviour change.
//!
//! Rules for every future JNI entry (PLAN.md §4, RISKS.md R2):
//! - Never panic across JNI: wrap the body in `catch_unwind`, return the
//!   documented error code on panic. A panic crossing JNI aborts the process.
//! - Validate like the C does: null input -> error code, never `unwrap()`.
//! - Breadcrumb first, via the C ring (`splendor_native_breadcrumb`).

use jni::sys::{jint, jobject, JNIEnv};
use std::ffi::c_char;
use std::panic::catch_unwind;

// FFI into the C breadcrumb ring (native_breadcrumb.c, same .so).
extern "C" {
    fn splendor_native_breadcrumb(entry: *const c_char);
}

/// Phase 0 chain proof. Returns a fixed value (42). NEVER called by the app.
#[no_mangle]
pub extern "system" fn Java_com_assistant_NativeBridge_nativeHelloRust(
    _env: JNIEnv,
    _thiz: jobject,
) -> jint {
    match catch_unwind(|| {
        // Breadcrumb first, exactly as the C entries do. NUL-terminated
        // byte literal: no allocation, no fallible conversion.
        unsafe {
            splendor_native_breadcrumb(b"nativeHelloRust\0".as_ptr() as *const c_char);
        }
        42 as jint
    }) {
        Ok(v) => v,
        Err(_) => -1,
    }
}
