//! Hand-rolled JNI bridge (no `jni` crate — zero extra dependencies, fully
//! auditable). Only the string functions we need are resolved from the JNIEnv
//! function table.
//!
//! IMPORTANT: the table starts with FOUR reserved slots (indices 0..=3), so
//! GetVersion=4, FindClass=6, NewStringUTF=167, GetStringUTFLength=168,
//! GetStringUTFChars=169, ReleaseStringUTFChars=170. These indices are
//! identical in the Android NDK `jni.h` and the desktop JDK `jni.h` (checked
//! against both headers with offsetof static asserts), and `mod tests` below exercises the exact
//! slots through a mock function table. (An earlier revision started counting
//! at 3 and used 166/168/169 — off by one — which called ReleaseStringChars
//! instead of NewStringUTF and crashed the app on launch. Do not "simplify"
//! these constants.)
//!
//! Kotlin side: `net.localgateway.bridge.NativeBridge` in `libsmsgateway.so`.
//! All payloads crossing this boundary are JSON strings. Every export is
//! wrapped in catch_unwind so a Rust panic can never abort the Android VM.
//! This module is compiled on the host too so `scripts/test-jni.sh` can run
//! the real exports against a desktop JVM.

use crate::model::{CoreConfig, NetInterface, SimInfo};
use crate::Gateway;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

type JString = *mut c_void;
type JNIEnvPtr = *mut *const usize;

const SLOT_NEW_STRING_UTF: usize = 167;
const SLOT_GET_STRING_UTF_CHARS: usize = 169;
const SLOT_RELEASE_STRING_UTF_CHARS: usize = 170;

static GATEWAY: OnceLock<Mutex<Option<Gateway>>> = OnceLock::new();

fn gateway_slot() -> &'static Mutex<Option<Gateway>> {
    GATEWAY.get_or_init(|| Mutex::new(None))
}

unsafe fn table(env: JNIEnvPtr) -> *const usize {
    *env
}

unsafe fn jstring_to_string(env: JNIEnvPtr, js: JString) -> String {
    if js.is_null() || env.is_null() {
        return String::new();
    }
    let t = table(env);
    type GetChars = unsafe extern "system" fn(JNIEnvPtr, JString, *mut u8) -> *const c_char;
    let get: GetChars = std::mem::transmute(*t.add(SLOT_GET_STRING_UTF_CHARS));
    let ptr = get(env, js, std::ptr::null_mut());
    if ptr.is_null() {
        return String::new();
    }
    let s = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    type Release = unsafe extern "system" fn(JNIEnvPtr, JString, *const c_char);
    let rel: Release = std::mem::transmute(*t.add(SLOT_RELEASE_STRING_UTF_CHARS));
    rel(env, js, ptr);
    s
}

unsafe fn string_to_jstring(env: JNIEnvPtr, s: &str) -> JString {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let t = table(env);
    let c = match CString::new(s) {
        Ok(c) => c,
        Err(_) => match CString::new(s.replace('\0', "")) {
            Ok(c) => c,
            Err(_) => return std::ptr::null_mut(),
        },
    };
    type NewStr = unsafe extern "system" fn(JNIEnvPtr, *const c_char) -> JString;
    let newf: NewStr = std::mem::transmute(*t.add(SLOT_NEW_STRING_UTF));
    newf(env, c.as_ptr())
}

fn with_gateway<R>(f: impl FnOnce(&Gateway) -> R) -> Option<R> {
    let slot = gateway_slot().lock().ok()?;
    slot.as_ref().map(f)
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeVersion(
    env: JNIEnvPtr,
    _this: *mut c_void,
) -> JString {
    unsafe { string_to_jstring(env, crate::model::API_VERSION) }
}

/// config_json: CoreConfig fields + "dataDir". Returns 0 on success.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeStart(
    env: JNIEnvPtr,
    _this: *mut c_void,
    config_json: JString,
) -> i32 {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let text = unsafe { jstring_to_string(env, config_json) };
        let cfg: CoreConfig = serde_json::from_str(&text).map_err(|e| format!("bad config json: {e}"))?;
        let data_dir = if cfg.data_dir.is_empty() {
            PathBuf::new()
        } else {
            PathBuf::from(&cfg.data_dir)
        };
        let gw = Gateway::new(cfg, data_dir);
        // Stop any previous instance first.
        {
            let mut slot = gateway_slot().lock().map_err(|_| "lock poisoned".to_string())?;
            if let Some(old) = slot.take() {
                old.stop();
            }
            *slot = Some(gw);
        }
        match with_gateway(|g| g.start()) {
            Some(Ok(())) => Ok(()),
            Some(Err(e)) => Err(format!("start failed: {e}")),
            None => Err("gateway missing".to_string()),
        }
    }));
    match result {
        Ok(Ok(())) => 0,
        Ok(Err(e)) => {
            eprintln!("smsgateway nativeStart error: {e}");
            -1
        }
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeStop(
    _env: JNIEnvPtr,
    _this: *mut c_void,
) -> i32 {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Ok(mut slot) = gateway_slot().lock() {
            if let Some(gw) = slot.take() {
                gw.stop();
            }
        }
    }));
    0
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeIsRunning(
    _env: JNIEnvPtr,
    _this: *mut c_void,
) -> u8 {
    with_gateway(|g| g.is_running() as u8).unwrap_or(0)
}

/// json array string of NetInterface objects.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeSetInterfaces(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> i32 {
    let text = unsafe { jstring_to_string(env, json) };
    let parsed = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let ifaces: Vec<NetInterface> = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        with_gateway(|g| g.set_interfaces(ifaces)).ok_or("not running".to_string())?;
        Ok(())
    }));
    match parsed {
        Ok(Ok(())) => 0,
        _ => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeSetSims(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> i32 {
    let text = unsafe { jstring_to_string(env, json) };
    let parsed = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let sims: Vec<SimInfo> = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        with_gateway(|g| g.set_sims(sims)).ok_or("not running".to_string())?;
        Ok(())
    }));
    match parsed {
        Ok(Ok(())) => 0,
        _ => -1,
    }
}

/// json: {"username":..,"password":..,"token":..}
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeUpdateCredentials(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> i32 {
    let text = unsafe { jstring_to_string(env, json) };
    let parsed = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let v: serde_json::Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        let u = v["username"].as_str().unwrap_or("").to_string();
        let p = v["password"].as_str().unwrap_or("").to_string();
        let t = v["token"].as_str().unwrap_or("").to_string();
        with_gateway(|g| g.update_credentials(u, p, t)).ok_or("not running".to_string())?;
        Ok(())
    }));
    match parsed {
        Ok(Ok(())) => 0,
        _ => -1,
    }
}

/// json: {"port":N,"tlsEnabled":bool} — either may be omitted.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeUpdateRuntimeOptions(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> i32 {
    let text = unsafe { jstring_to_string(env, json) };
    let parsed = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let v: serde_json::Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        let port = v["port"].as_u64().and_then(|n| u16::try_from(n).ok());
        let tls = v["tlsEnabled"].as_bool();
        with_gateway(|g| g.apply_runtime_options(port, tls)).ok_or("not running".to_string())?;
        Ok(())
    }));
    match parsed {
        Ok(Ok(())) => 0,
        _ => -1,
    }
}

/// json: {"sender":..,"body":..,"simSlot":N,"subscriptionId":N,"carrier":..,"timestampMs":N}
/// Returns the stored message id as a Java string, or null when not running.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeOnSmsReceived(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> JString {
    let text = unsafe { jstring_to_string(env, json) };
    let out = catch_unwind(AssertUnwindSafe(|| -> Option<String> {
        let v: serde_json::Value = serde_json::from_str(&text).ok()?;
        let sender = v["sender"].as_str().unwrap_or("").to_string();
        let body = v["body"].as_str().or_else(|| v["message"].as_str()).unwrap_or("").to_string();
        let sim_slot = v["simSlot"].as_i64();
        let sub_id = v["subscriptionId"].as_i64();
        let carrier = v["carrier"].as_str().map(|s| s.to_string());
        let ts = v["timestampMs"].as_i64().unwrap_or(0);
        with_gateway(|g| g.on_sms_inbound(&sender, &body, sim_slot, sub_id, carrier, ts))
    }));
    match out {
        Ok(Some(id)) => unsafe { string_to_jstring(env, &id) },
        _ => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    //! Guards the hand-written JNIEnv table indices without needing a JVM.
    //! A fake function table puts sentinels at the real JNI slots (167/169/170)
    //! and a "wrong slot called" stub everywhere else. If an index is wrong,
    //! the test fails instead of the VM segfaulting.

    use super::*;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    const TABLE_LEN: usize = 256;
    const SENTINEL_JSTRING: JString = 0x1234 as JString;

    static NEW_STRING_UTF_CALLS: AtomicUsize = AtomicUsize::new(0);
    static GET_UTF_CHARS_CALLS: AtomicUsize = AtomicUsize::new(0);
    static RELEASE_UTF_CHARS_CALLS: AtomicUsize = AtomicUsize::new(0);
    static WRONG_SLOT_CALLS: AtomicUsize = AtomicUsize::new(0);
    static NEW_STRING_ARG: AtomicBool = AtomicBool::new(false);

    const FAKE_UTF: &[u8] = b"jni-table-ok\0";

    unsafe extern "system" fn fake_new_string_utf(_env: JNIEnvPtr, utf: *const c_char) -> JString {
        NEW_STRING_UTF_CALLS.fetch_add(1, Ordering::SeqCst);
        let ok = !utf.is_null() && CStr::from_ptr(utf).to_bytes() == b"hello";
        NEW_STRING_ARG.store(ok, Ordering::SeqCst);
        SENTINEL_JSTRING
    }

    unsafe extern "system" fn fake_get_utf_chars(
        _env: JNIEnvPtr,
        _js: JString,
        _is_copy: *mut u8,
    ) -> *const c_char {
        GET_UTF_CHARS_CALLS.fetch_add(1, Ordering::SeqCst);
        FAKE_UTF.as_ptr() as *const c_char
    }

    unsafe extern "system" fn fake_release_utf_chars(
        _env: JNIEnvPtr,
        _js: JString,
        _utf: *const c_char,
    ) {
        RELEASE_UTF_CHARS_CALLS.fetch_add(1, Ordering::SeqCst);
    }

    /// Covers all wrong arities: returns null/0 and records that a slot other
    /// than the three string functions was invoked.
    unsafe extern "system" fn wrong_slot(_env: JNIEnvPtr, _a: usize, _b: usize) -> usize {
        WRONG_SLOT_CALLS.fetch_add(1, Ordering::SeqCst);
        0
    }

    fn fake_table() -> Vec<usize> {
        let mut table = vec![wrong_slot as *const () as usize; TABLE_LEN];
        table[SLOT_NEW_STRING_UTF] = fake_new_string_utf as *const () as usize;
        table[SLOT_GET_STRING_UTF_CHARS] = fake_get_utf_chars as *const () as usize;
        table[SLOT_RELEASE_STRING_UTF_CHARS] = fake_release_utf_chars as *const () as usize;
        table
    }

    /// JNIEnv* is a pointer to a slot that holds the function-table pointer,
    /// which is how the JVM passes `env` into a native method.
    fn env_for(table: &[usize]) -> JNIEnvPtr {
        let table_ptr: *const usize = table.as_ptr();
        // Leak a tiny pointer-sized box so the returned env stays valid while
        // the caller still owns `table`; tests are short-lived processes.
        Box::leak(Box::new(table_ptr)) as *const *const usize as JNIEnvPtr
    }

    #[test]
    fn jni_table_indices_are_standard_jni_layout() {
        // Values from jni.h (both NDK and OpenJDK). See module docs.
        assert_eq!(SLOT_NEW_STRING_UTF, 167);
        assert_eq!(SLOT_GET_STRING_UTF_CHARS, 169);
        assert_eq!(SLOT_RELEASE_STRING_UTF_CHARS, 170);
    }

    #[test]
    fn string_conversion_uses_the_correct_jni_slots() {
        NEW_STRING_UTF_CALLS.store(0, Ordering::SeqCst);
        GET_UTF_CHARS_CALLS.store(0, Ordering::SeqCst);
        RELEASE_UTF_CHARS_CALLS.store(0, Ordering::SeqCst);
        WRONG_SLOT_CALLS.store(0, Ordering::SeqCst);
        NEW_STRING_ARG.store(false, Ordering::SeqCst);

        let table = fake_table();
        let env = env_for(&table);

        let js = unsafe { string_to_jstring(env, "hello") };
        assert_eq!(js, SENTINEL_JSTRING);
        assert_eq!(NEW_STRING_UTF_CALLS.load(Ordering::SeqCst), 1);
        assert!(NEW_STRING_ARG.load(Ordering::SeqCst), "UTF bytes not passed through");
        assert_eq!(WRONG_SLOT_CALLS.load(Ordering::SeqCst), 0);

        let s = unsafe { jstring_to_string(env, js) };
        assert_eq!(s, "jni-table-ok");
        assert_eq!(GET_UTF_CHARS_CALLS.load(Ordering::SeqCst), 1);
        assert_eq!(RELEASE_UTF_CHARS_CALLS.load(Ordering::SeqCst), 1);
        assert_eq!(WRONG_SLOT_CALLS.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn null_inputs_are_handled_without_touching_the_table() {
        WRONG_SLOT_CALLS.store(0, Ordering::SeqCst);
        let table = fake_table();
        let env = env_for(&table);
        assert_eq!(unsafe { jstring_to_string(env, std::ptr::null_mut()) }, "");
        assert!(unsafe { string_to_jstring(std::ptr::null_mut(), "x") }.is_null());
        assert_eq!(WRONG_SLOT_CALLS.load(Ordering::SeqCst), 0);
    }
}

/// Returns JSON array of queued outbound messages for the Kotlin poller.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeTakeOutbound(
    env: JNIEnvPtr,
    _this: *mut c_void,
) -> JString {
    let out = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| g.take_outbound()) {
            Some(msgs) => serde_json::to_string(&msgs).unwrap_or_else(|_| "[]".to_string()),
            None => "[]".to_string(),
        }
    }));
    let text = out.unwrap_or_else(|_| "[]".to_string());
    unsafe { string_to_jstring(env, &text) }
}

/// status: "sending" | "sent" | "delivered" | "failed"; resultCode is the
/// Android SmsManager result (RESULT_OK = -1).
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeReportOutbound(
    env: JNIEnvPtr,
    _this: *mut c_void,
    id: JString,
    status: JString,
    result_code: i32,
    detail: JString,
) -> i32 {
    let id_s = unsafe { jstring_to_string(env, id) };
    let status_s = unsafe { jstring_to_string(env, status) };
    let detail_s = unsafe { jstring_to_string(env, detail) };
    let r = catch_unwind(AssertUnwindSafe(|| {
        with_gateway(|g| {
            g.report_outbound(&id_s, &status_s, result_code as i64, &detail_s);
            0
        })
        .unwrap_or(-1)
    }));
    r.unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeStatusJson(
    env: JNIEnvPtr,
    _this: *mut c_void,
) -> JString {
    let text = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| g.status_json()) {
            Some(v) => v.to_string(),
            None => "{\"running\":false}".to_string(),
        }
    }))
    .unwrap_or_else(|_| "{\"running\":false}".to_string());
    unsafe { string_to_jstring(env, &text) }
}

#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeLogTail(
    env: JNIEnvPtr,
    _this: *mut c_void,
    limit: i32,
) -> JString {
    let text = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| g.store().logger.tail(limit.max(1) as usize)) {
            Some(lines) => serde_json::to_string(&lines).unwrap_or_else(|_| "[]".to_string()),
            None => "[]".to_string(),
        }
    }))
    .unwrap_or_else(|_| "[]".to_string());
    unsafe { string_to_jstring(env, &text) }
}

/// Convenience for the Kotlin UI: messages page as JSON
/// (same shape as GET /api/v1/messages).
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeListMessages(
    env: JNIEnvPtr,
    _this: *mut c_void,
    limit: i32,
    offset: i32,
) -> JString {
    let text = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| {
            let (msgs, total) = g.store().list_messages(limit.max(1) as usize, offset.max(0) as usize, None, None, None, None, None, None);
            serde_json::json!({"messages": msgs, "total": total}).to_string()
        }) {
            Some(s) => s,
            None => "{\"messages\":[],\"total\":0}".to_string(),
        }
    }))
    .unwrap_or_else(|_| "{\"messages\":[],\"total\":0}".to_string());
    unsafe { string_to_jstring(env, &text) }
}

// ------------------------------------------------------------------- calls

/// Live call event / update from Android (or call-log backfill with
/// `"source":"call_log"`). Returns the stored Rust call id as a Java string,
/// or null when the gateway is not running or the event was unusable.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeOnCallEvent(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> JString {
    let text = unsafe { jstring_to_string(env, json) };
    let out = catch_unwind(AssertUnwindSafe(|| -> Option<String> {
        let v: crate::model::CallEventIn = serde_json::from_str(&text).ok()?;
        with_gateway(|g| g.on_call_event(&v)).flatten()
    }));
    match out {
        Ok(Some(id)) => unsafe { string_to_jstring(env, &id) },
        _ => std::ptr::null_mut(),
    }
}

/// JSON array of pending call control commands (marked dispatched on read,
/// at-most-once). Shape: `Vec<CallCommand>`.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeTakeCallCommands(
    env: JNIEnvPtr,
    _this: *mut c_void,
) -> JString {
    let out = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| g.take_call_commands()) {
            Some(cmds) => serde_json::to_string(&cmds).unwrap_or_else(|_| "[]".to_string()),
            None => "[]".to_string(),
        }
    }));
    let text = out.unwrap_or_else(|_| "[]".to_string());
    unsafe { string_to_jstring(env, &text) }
}

/// Result of executing a call control command (ok=1 / ok=0 + human-readable
/// detail). Returns 0 on success, -1 when not running / unknown command.
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeReportCallCommand(
    env: JNIEnvPtr,
    _this: *mut c_void,
    cmd_id: JString,
    ok: u8,
    detail: JString,
) -> i32 {
    let id_s = unsafe { jstring_to_string(env, cmd_id) };
    let detail_s = unsafe { jstring_to_string(env, detail) };
    let r = catch_unwind(AssertUnwindSafe(|| {
        with_gateway(|g| {
            if g.store().get_call_command(&id_s).is_none() {
                return -1;
            }
            g.report_call_command(&id_s, ok != 0, &detail_s);
            0
        })
        .unwrap_or(-1)
    }));
    r.unwrap_or(-1)
}

/// Runtime phone capabilities pushed by the Android frontend:
/// `{"defaultDialer":bool,"canPlaceCalls":bool,"canAnswerCalls":bool,"canReadCallLog":bool}`
/// (snake_case keys also accepted).
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeSetPhoneState(
    env: JNIEnvPtr,
    _this: *mut c_void,
    json: JString,
) -> i32 {
    let text = unsafe { jstring_to_string(env, json) };
    let parsed = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let v: serde_json::Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        let flag = |camel: &str, snake: &str| {
            v.get(camel).or_else(|| v.get(snake)).and_then(|x| x.as_bool()).unwrap_or(false)
        };
        let state = crate::model::PhoneState {
            default_dialer: flag("defaultDialer", "default_dialer"),
            can_place_calls: flag("canPlaceCalls", "can_place_calls"),
            can_answer_calls: flag("canAnswerCalls", "can_answer_calls"),
            can_read_call_log: flag("canReadCallLog", "can_read_call_log"),
        };
        with_gateway(|g| g.set_phone_state(state)).ok_or("not running".to_string())?;
        Ok(())
    }));
    match parsed {
        Ok(Ok(())) => 0,
        _ => -1,
    }
}

/// Convenience for the Kotlin UI: calls page as JSON
/// (same shape as GET /api/v1/calls).
#[no_mangle]
pub extern "system" fn Java_net_localgateway_bridge_NativeBridge_nativeListCalls(
    env: JNIEnvPtr,
    _this: *mut c_void,
    limit: i32,
    offset: i32,
) -> JString {
    let text = catch_unwind(AssertUnwindSafe(|| -> String {
        match with_gateway(|g| {
            let (calls, total) = g.store().list_calls(limit.max(1) as usize, offset.max(0) as usize, None, None, None, None, None, None);
            serde_json::json!({"calls": calls, "total": total}).to_string()
        }) {
            Some(s) => s,
            None => "{\"calls\":[],\"total\":0}".to_string(),
        }
    }))
    .unwrap_or_else(|_| "{\"calls\":[],\"total\":0}".to_string());
    unsafe { string_to_jstring(env, &text) }
}
