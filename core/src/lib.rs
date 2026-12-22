//! podcore: all of AirPods Cover's logic. The Kotlin side only scans, draws and taps.

pub mod aap;
pub mod advert;
pub mod estimate;
pub mod tracker;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard};
use tracker::State;

struct Core {
    state: State,
    path: Option<PathBuf>,
}

static CORE: Mutex<Option<Core>> = Mutex::new(None);

fn core() -> MutexGuard<'static, Option<Core>> {
    CORE.lock().unwrap_or_else(|e| e.into_inner())
}

impl Core {
    fn load(path: PathBuf) -> Self {
        let state = std::fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        Self { state, path: Some(path) }
    }

    fn save(&self) {
        let Some(path) = &self.path else { return };
        if let Ok(json) = serde_json::to_string(&self.state) {
            let tmp = path.with_extension("tmp");
            if std::fs::write(&tmp, json).is_ok() {
                let _ = std::fs::rename(&tmp, path);
            }
        }
    }
}

/// Run `f` on the loaded core (or a blank in-memory one) and save if it says so.
fn with_core<R>(f: impl FnOnce(&mut State) -> (R, bool)) -> R {
    let mut guard = core();
    let c = guard.get_or_insert_with(|| Core { state: State::default(), path: None });
    let (r, changed) = f(&mut c.state);
    if changed {
        c.save();
    }
    r
}

fn jbool(b: bool) -> jboolean {
    if b { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeInit<'l>(
    mut env: JNIEnv<'l>,
    _cls: JClass<'l>,
    path: JString<'l>,
) {
    let Ok(path) = env.get_string(&path) else { return };
    let path = PathBuf::from(String::from(path));
    let mut guard = core();
    if guard.as_ref().and_then(|c| c.path.as_ref()) != Some(&path) {
        *guard = Some(Core::load(path));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeAdvert<'l>(
    env: JNIEnv<'l>,
    _cls: JClass<'l>,
    data: JByteArray<'l>,
    now_ms: jlong,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(data) else { return JNI_FALSE };
    jbool(with_core(|s| {
        let changed = s.on_advert(&bytes, now_ms);
        (changed, changed)
    }))
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeSetLevel<'l>(
    _env: JNIEnv<'l>,
    _cls: JClass<'l>,
    pct: jint,
    now_ms: jlong,
) {
    with_core(|s| (s.set_level(pct.clamp(0, 100) as u8, now_ms), true))
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeStart<'l>(
    _env: JNIEnv<'l>,
    _cls: JClass<'l>,
    now_ms: jlong,
) -> jboolean {
    jbool(with_core(|s| {
        let ok = s.start(now_ms);
        (ok, ok)
    }))
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeStop<'l>(
    _env: JNIEnv<'l>,
    _cls: JClass<'l>,
    now_ms: jlong,
) {
    with_core(|s| (s.stop(now_ms), true))
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeSnapshot<'l>(
    env: JNIEnv<'l>,
    _cls: JClass<'l>,
    now_ms: jlong,
) -> jstring {
    let json = with_core(|s| (serde_json::to_string(&s.snapshot(now_ms)).unwrap_or_default(), false));
    env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativePowerShare<'l>(
    _env: JNIEnv<'l>,
    _cls: JClass<'l>,
    tx_event: jint,
    now_ms: jlong,
) -> jboolean {
    jbool(with_core(|s| {
        let changed = s.on_power_share(tx_event, now_ms);
        (changed, changed)
    }))
}

#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeAap<'l>(
    env: JNIEnv<'l>,
    _cls: JClass<'l>,
    packet: JByteArray<'l>,
    now_ms: jlong,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(packet) else { return JNI_FALSE };
    jbool(with_core(|s| {
        let changed = s.on_aap_packet(&bytes, now_ms);
        (changed, changed)
    }))
}

/// The packets to send after connecting: handshake, then "notify all".
#[no_mangle]
pub extern "system" fn Java_com_smackanoodle_airpodscover_Core_nativeAapHello<'l>(
    env: JNIEnv<'l>,
    _cls: JClass<'l>,
    index: jint,
) -> jni::sys::jbyteArray {
    let packet: &[u8] = match index {
        0 => &aap::HANDSHAKE,
        1 => &aap::NOTIFY_ALL,
        _ => return std::ptr::null_mut(),
    };
    env.byte_array_from_slice(packet).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}
