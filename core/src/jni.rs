//! Zero-dependency JNI bridge for `com.beamsync.attendance.bridge.BeamSyncNative`.
//!
//! Uses standard `JNINativeInterface` vtable slots verified against the Android NDK `jni.h`
//! so `beamsync-core` builds offline with no external crate dependencies.

use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::ptr;
use std::slice;

use crate::{CheckInResult, SessionConfig, SessionManager, TokenCodec};

pub type JNIEnv = *const *const *const c_void;
pub type JClass = *mut c_void;
pub type JString = *mut c_void;
pub type JByteArray = *mut c_void;
pub type JInt = i32;
pub type JLong = i64;
pub type JSize = i32;
pub type JBoolean = u8;

const JNI_ABORT: JInt = 2;

const IDX_NEW_STRING_UTF: usize = 167;
const IDX_GET_STRING_UTF_CHARS: usize = 169;
const IDX_RELEASE_STRING_UTF_CHARS: usize = 170;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_NEW_BYTE_ARRAY: usize = 176;
const IDX_GET_BYTE_ARRAY_ELEMENTS: usize = 184;
const IDX_RELEASE_BYTE_ARRAY_ELEMENTS: usize = 192;
const IDX_SET_BYTE_ARRAY_REGION: usize = 208;

unsafe fn vtable_fn<F: Copy>(env: JNIEnv, idx: usize) -> F {
    let table = *env;
    let ptr = *table.add(idx);
    std::mem::transmute_copy(&ptr)
}

unsafe fn jstring_to_string(env: JNIEnv, s: JString) -> Option<String> {
    if env.is_null() || s.is_null() {
        return None;
    }
    let get_chars: unsafe extern "C" fn(JNIEnv, JString, *mut JBoolean) -> *const c_char =
        vtable_fn(env, IDX_GET_STRING_UTF_CHARS);
    let release_chars: unsafe extern "C" fn(JNIEnv, JString, *const c_char) =
        vtable_fn(env, IDX_RELEASE_STRING_UTF_CHARS);

    let chars = get_chars(env, s, ptr::null_mut());
    if chars.is_null() {
        return None;
    }
    let out = CStr::from_ptr(chars).to_string_lossy().into_owned();
    release_chars(env, s, chars);
    Some(out)
}

unsafe fn string_to_jstring(env: JNIEnv, text: &str) -> JString {
    let new_str: unsafe extern "C" fn(JNIEnv, *const c_char) -> JString =
        vtable_fn(env, IDX_NEW_STRING_UTF);
    let cstr = CString::new(text.replace('\0', "")).unwrap_or_else(|_| CString::new("").unwrap());
    new_str(env, cstr.as_ptr())
}

unsafe fn jbytearray_to_vec(env: JNIEnv, arr: JByteArray) -> Vec<u8> {
    if env.is_null() || arr.is_null() {
        return Vec::new();
    }
    let get_len: unsafe extern "C" fn(JNIEnv, JByteArray) -> JSize =
        vtable_fn(env, IDX_GET_ARRAY_LENGTH);
    let get_elems: unsafe extern "C" fn(JNIEnv, JByteArray, *mut JBoolean) -> *mut i8 =
        vtable_fn(env, IDX_GET_BYTE_ARRAY_ELEMENTS);
    let release_elems: unsafe extern "C" fn(JNIEnv, JByteArray, *mut i8, JInt) =
        vtable_fn(env, IDX_RELEASE_BYTE_ARRAY_ELEMENTS);

    let len = get_len(env, arr);
    if len <= 0 {
        return Vec::new();
    }
    let elems = get_elems(env, arr, ptr::null_mut());
    if elems.is_null() {
        return Vec::new();
    }
    let out = slice::from_raw_parts(elems as *const u8, len as usize).to_vec();
    release_elems(env, arr, elems, JNI_ABORT);
    out
}

unsafe fn slice_to_jbytearray(env: JNIEnv, bytes: &[u8]) -> JByteArray {
    let new_arr: unsafe extern "C" fn(JNIEnv, JSize) -> JByteArray =
        vtable_fn(env, IDX_NEW_BYTE_ARRAY);
    let set_region: unsafe extern "C" fn(JNIEnv, JByteArray, JSize, JSize, *const i8) =
        vtable_fn(env, IDX_SET_BYTE_ARRAY_REGION);

    let arr = new_arr(env, bytes.len() as JSize);
    if !arr.is_null() && !bytes.is_empty() {
        set_region(env, arr, 0, bytes.len() as JSize, bytes.as_ptr() as *const i8);
    }
    arr
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_beamsync_attendance_bridge_BeamSyncNative_nativeIssueToken(
    env: JNIEnv,
    _class: JClass,
    secret: JByteArray,
    room_id: JString,
    student_id: JString,
    device_id: JByteArray,
    issued_at_secs: JLong,
    nonce: JInt,
) -> JByteArray {
    let secret_bytes = jbytearray_to_vec(env, secret);
    let Some(room) = jstring_to_string(env, room_id) else {
        return ptr::null_mut();
    };
    let Some(student) = jstring_to_string(env, student_id) else {
        return ptr::null_mut();
    };
    let device_bytes = jbytearray_to_vec(env, device_id);
    let Ok(device_id_arr): Result<[u8; 8], _> = device_bytes.try_into() else {
        return ptr::null_mut();
    };

    match TokenCodec::issue(
        &secret_bytes,
        &room,
        &student,
        device_id_arr,
        issued_at_secs.max(0) as u64,
        nonce as u32,
    ) {
        Ok(bytes) => slice_to_jbytearray(env, &bytes),
        Err(_) => ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_beamsync_attendance_bridge_BeamSyncNative_nativeCreateSession(
    env: JNIEnv,
    _class: JClass,
    room_id: JString,
    secret: JByteArray,
    max_age_secs: JLong,
    rssi_threshold: JInt,
) -> JLong {
    let Some(room) = jstring_to_string(env, room_id) else {
        return 0;
    };
    let secret_bytes = jbytearray_to_vec(env, secret);
    let manager = Box::new(SessionManager::new(SessionConfig {
        room_id: room,
        secret: secret_bytes,
        max_token_age_secs: max_age_secs.max(1) as u64,
        rssi_threshold_dbm: rssi_threshold as i16,
        stale_timeout_secs: Some(300),
    }));
    Box::into_raw(manager) as JLong
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_beamsync_attendance_bridge_BeamSyncNative_nativeProcessPacket(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    packet: JByteArray,
    rssi_dbm: JInt,
    now_secs: JLong,
) -> JString {
    if handle == 0 {
        return string_to_jstring(env, "ERR|No active session");
    }
    let manager = &mut *(handle as *mut SessionManager);
    let bytes = jbytearray_to_vec(env, packet);

    let msg = match manager.process_packet(&bytes, rssi_dbm as i16, now_secs.max(0) as u64) {
        Ok(CheckInResult::CheckedIn(rec)) => {
            format!("OK|CHECKED_IN|{}|{}", rec.student_id, rec.check_in_count)
        }
        Ok(CheckInResult::Refreshed(rec)) => {
            format!("OK|REFRESHED|{}|{}", rec.student_id, rec.check_in_count)
        }
        Ok(CheckInResult::OutOfRange { student_id, rssi_dbm }) => {
            format!("IGNORED|OUT_OF_RANGE|{student_id}|{rssi_dbm}")
        }
        Ok(CheckInResult::DeviceConflict {
            student_id,
            bound_student_id,
        }) => {
            format!("ERR|DEVICE_CONFLICT|{student_id}|{bound_student_id}")
        }
        Err(err) => format!("ERR|{err}"),
    };
    string_to_jstring(env, &msg)
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_beamsync_attendance_bridge_BeamSyncNative_nativeGetRoster(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
) -> JString {
    if handle == 0 {
        return string_to_jstring(env, "");
    }
    let manager = &*(handle as *const SessionManager);
    let lines: Vec<String> = manager
        .roster()
        .into_iter()
        .map(|r| {
            format!(
                "{}\t{}\t{}\t{}\t{}",
                r.student_id, r.first_seen_secs, r.last_seen_secs, r.best_rssi_dbm, r.check_in_count
            )
        })
        .collect();
    string_to_jstring(env, &lines.join("\n"))
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_beamsync_attendance_bridge_BeamSyncNative_nativeDestroySession(
    _env: JNIEnv,
    _class: JClass,
    handle: JLong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut SessionManager));
    }
}
