//! podcore: all of AirPods Cover's logic. The Kotlin side only receives broadcasts,
//! holds sockets, draws, and does what the core's events ask.

pub mod aap;
pub mod advert;
pub mod anim;
pub mod estimate;
pub mod pods;
pub mod tracker;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use pods::Buds;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard};
use tracker::State;

/// What's saved between runs.
#[derive(Default, Serialize, Deserialize)]
struct Saved {
    #[serde(default)]
    tracker: State,
    #[serde(default)]
    buds: Buds,
}

#[derive(Default)]
pub struct Core {
    pub tracker: State,
    pub buds: Buds,
    pub anim: Option<anim::Player>,
    /// AAP can't be used on this phone (no socket), so the animation falls back to a timed sequence.
    pub aap_unavailable: bool,
    was_open: bool,
    path: Option<PathBuf>,
}

impl Core {
    fn load(path: PathBuf) -> Self {
        let text = std::fs::read_to_string(&path).unwrap_or_default();
        let saved: Saved = serde_json::from_str::<Saved>(&text)
            .ok()
            .filter(|_| text.contains("\"tracker\""))
            .or_else(|| serde_json::from_str::<State>(&text).ok().map(|tracker| Saved { tracker, ..Default::default() }))
            .unwrap_or_default();
        Self { tracker: saved.tracker, buds: saved.buds, path: Some(path), ..Default::default() }
    }

    fn save(&self) {
        let Some(path) = &self.path else { return };
        let saved = Saved { tracker: self.tracker.clone(), buds: self.buds.clone() };
        if let Ok(json) = serde_json::to_string(&saved) {
            let tmp = path.with_extension("tmp");
            if std::fs::write(&tmp, json).is_ok() {
                let _ = std::fs::rename(&tmp, path);
            }
        }
    }

    /// Follow the buds with the case animation (the Decky plugin's `drive`).
    pub fn drive(&mut self, now_ms: i64) {
        let open = self.buds.case_open();
        let out = self.buds.buds_out();
        let hold = (self.buds.config.lid_hold_s * 1000.0) as i64;
        let timed = self.aap_unavailable && self.buds.paired;
        if let Some(p) = self.anim.as_mut() {
            if !open {
                if p.goal() != "closed" {
                    p.play_to("closed", now_ms);
                }
            } else if !self.was_open || p.goal() == "closed" {
                match out {
                    Some([l, r]) => {
                        p.open_lid(now_ms);
                        p.set_sides(l, r, now_ms);
                    }
                    // No AAP here: timed pull-out. Otherwise wait on the open lid for AAP
                    // (unpaired buds can't report anything yet, so they stay in too).
                    None if timed => p.play_full(hold, now_ms),
                    None => p.open_lid(now_ms),
                }
            } else if let Some([l, r]) = out {
                p.set_sides(l, r, now_ms);
            }
        }
        self.was_open = open;
    }

    /// What the UI can see: the charge snapshot (reading time to the minute), the buds,
    /// pending events and the animation's goal. Adverts arrive several times a second
    /// and mostly repeat themselves; comparing this keeps them from waking the UI and
    /// rewriting state.json each time.
    fn signature(&self, now_ms: i64) -> String {
        let mut snap = serde_json::to_value(self.tracker.snapshot(now_ms)).unwrap_or_default();
        if let Some(o) = snap.as_object_mut() {
            // Times to the minute, the level to the shown whole percent; the rest of
            // the estimate's churn (re-anchoring every advert) isn't visible.
            for k in ["reading_at_ms", "full_at_ms"] {
                if let Some(ms) = o.get(k).and_then(serde_json::Value::as_i64) {
                    o.insert(k.into(), (ms / 60_000).into());
                }
            }
            if let Some(p) = o.get("case_pct").and_then(serde_json::Value::as_f64) {
                o.insert("case_pct".into(), (p.round() as i64).into());
            }
            o.remove("remaining_s");
            o.remove("estimated");
        }
        let anim = self.anim.as_ref().map(|p| (p.goal().to_owned(), p.busy()));
        serde_json::to_string(&(snap, self.buds.view(), self.buds.has_events(), anim)).unwrap_or_default()
    }

    /// Run `f`, then say whether anything visible changed.
    fn changed_by(&mut self, now_ms: i64, f: impl FnOnce(&mut Self) -> bool) -> bool {
        let before = self.signature(now_ms);
        f(self) && self.signature(now_ms) != before
    }

    pub fn on_advert(&mut self, data: &[u8], addr: &str, rssi: i32, now_ms: i64) -> bool {
        self.changed_by(now_ms, |c| c.on_advert_inner(data, addr, rssi, now_ms))
    }

    fn on_advert_inner(&mut self, data: &[u8], addr: &str, rssi: i32, now_ms: i64) -> bool {
        match advert::decode(data) {
            Some(advert::Message::Status(st)) => {
                let mine = self.buds.config.device_mac.is_empty()
                    || addr.eq_ignore_ascii_case(&self.buds.config.device_mac);
                if mine {
                    self.tracker.on_advert(data, now_ms);
                }
                self.buds.on_advert(&st, addr, rssi, now_ms);
            }
            Some(advert::Message::LidClosed) => {
                self.tracker.on_advert(data, now_ms);
                self.buds.on_lid_closed();
            }
            None => return false,
        }
        self.drive(now_ms);
        true
    }

    pub fn on_aap(&mut self, packet: &[u8], now_ms: i64) -> bool {
        self.changed_by(now_ms, |c| c.on_aap_inner(packet, now_ms))
    }

    fn on_aap_inner(&mut self, packet: &[u8], now_ms: i64) -> bool {
        let Some(e) = aap::parse(packet) else { return false };
        if let aap::Event::Battery { battery, .. } = &e {
            self.tracker.on_aap(*battery, now_ms);
        }
        self.buds.on_aap(&e, now_ms);
        self.drive(now_ms);
        true
    }

    pub fn on_link(&mut self, up: bool, now_ms: i64) {
        self.buds.on_link(up, now_ms);
        self.drive(now_ms);
    }

    pub fn tick(&mut self, now_ms: i64) -> bool {
        self.buds.tick(now_ms);
        self.drive(now_ms);
        self.buds.wants_tick()
    }

    fn load_anim(&mut self, json: &str) -> bool {
        if self.anim.is_some() {
            return true;
        }
        let Ok(mut p) = anim::Player::load(json) else { return false };
        // Start on the pose the buds are in right now, without animating there.
        let pose = match (self.buds.case_open(), self.buds.buds_out()) {
            (false, _) => "closed",
            (true, Some([true, true])) => "both",
            (true, Some([true, false])) => "left",
            (true, Some([false, true])) => "right",
            (true, _) => "in",
        };
        p.jump(pose);
        self.anim = Some(p);
        self.was_open = self.buds.case_open();
        true
    }
}

static CORE: Mutex<Option<Core>> = Mutex::new(None);

fn core() -> MutexGuard<'static, Option<Core>> {
    CORE.lock().unwrap_or_else(|e| e.into_inner())
}

/// Run `f` on the loaded core (or a blank in-memory one) and save if it says so.
fn with_core<R>(f: impl FnOnce(&mut Core) -> (R, bool)) -> R {
    let mut guard = core();
    let c = guard.get_or_insert_with(Core::default);
    let (r, changed) = f(c);
    if changed {
        c.save();
    }
    r
}

fn jbool(b: bool) -> jboolean {
    if b { JNI_TRUE } else { JNI_FALSE }
}

fn jstr(env: &JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn jbytes(env: &JNIEnv, b: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(b).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn jstring_arg(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(String::from).unwrap_or_default()
}

/// Declares a JNI export for `com.smackanoodle.airpodscover.Core`.
macro_rules! jni_fn {
    ($name:ident ( $env:ident $(, $arg:ident : $ty:ty)* ) -> $ret:ty $body:block) => {
        #[no_mangle]
        #[allow(unused_mut, unused_variables)]
        pub extern "system" fn $name<'l>(mut $env: JNIEnv<'l>, _cls: JClass<'l> $(, $arg: $ty)*) -> $ret $body
    };
}

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeInit(env, path: JString<'l>) -> () {
    let path = PathBuf::from(jstring_arg(&mut env, &path));
    let mut guard = core();
    if guard.as_ref().and_then(|c| c.path.as_ref()) != Some(&path) {
        let anim = guard.as_mut().and_then(|c| c.anim.take());
        let mut c = Core::load(path);
        c.anim = anim;
        *guard = Some(c);
    }
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAdvert(env, data: JByteArray<'l>, addr: JString<'l>, rssi: jint, now_ms: jlong) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(&data) else { return JNI_FALSE };
    let addr = jstring_arg(&mut env, &addr);
    jbool(with_core(|c| {
        let changed = c.on_advert(&bytes, &addr, rssi, now_ms);
        (changed, changed)
    }))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeSetLevel(env, pct: jint, now_ms: jlong) -> () {
    with_core(|c| (c.tracker.set_level(pct.clamp(0, 100) as u8, now_ms), true))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeStart(env, now_ms: jlong) -> jboolean {
    jbool(with_core(|c| {
        let ok = c.tracker.start(now_ms);
        (ok, ok)
    }))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeStop(env, now_ms: jlong) -> () {
    with_core(|c| (c.tracker.stop(now_ms), true))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeSnapshot(env, now_ms: jlong) -> jstring {
    let json = with_core(|c| (serde_json::to_string(&c.tracker.snapshot(now_ms)).unwrap_or_default(), false));
    jstr(&env, json)
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativePowerShare(env, tx_event: jint, now_ms: jlong) -> jboolean {
    jbool(with_core(|c| {
        let changed = c.tracker.on_power_share(tx_event, now_ms);
        (changed, changed)
    }))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAap(env, packet: JByteArray<'l>, now_ms: jlong) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(&packet) else { return JNI_FALSE };
    jbool(with_core(|c| {
        let changed = c.on_aap(&bytes, now_ms);
        (changed, changed)
    }))
});

// The packets to send after connecting: handshake, then "notify all".
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAapHello(env, index: jint) -> jbyteArray {
    match index {
        0 => jbytes(&env, &aap::HANDSHAKE),
        1 => jbytes(&env, &aap::NOTIFY_ALL),
        _ => std::ptr::null_mut(),
    }
});

// 1 = AAP session live, 0 = closed, -1 = AAP can't be used on this phone.
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAapState(env, state: jint, now_ms: jlong) -> () {
    with_core(|c| {
        if state < 0 {
            c.aap_unavailable = true;
        } else {
            c.buds.on_aap_state(state == 1);
        }
        c.drive(now_ms);
        ((), false)
    })
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeLink(env, up: jboolean, now_ms: jlong) -> () {
    with_core(|c| (c.on_link(up != 0, now_ms), true))
});

// Which bonded device is ours (empty: none paired). Picks it as the device if unset.
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeSetPaired(env, mac: JString<'l>) -> () {
    let mac = jstring_arg(&mut env, &mac);
    with_core(|c| {
        c.buds.paired = !mac.is_empty();
        let changed = !mac.is_empty() && c.buds.config.device_mac != mac.to_uppercase();
        if changed {
            c.buds.config.device_mac = mac.to_uppercase();
        }
        ((), changed)
    })
});

// Every bonded AAP device's address, comma-separated (to tell an unpaired case apart).
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeSetBonded(env, macs: JString<'l>) -> () {
    let macs = jstring_arg(&mut env, &macs);
    with_core(|c| {
        c.buds.bonded = macs.split(',').filter(|m| !m.is_empty()).map(str::to_uppercase).collect();
        ((), false)
    })
});

// Returns true while the core wants to be ticked again (about once a second).
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeTick(env, now_ms: jlong) -> jboolean {
    jbool(with_core(|c| (c.tick(now_ms), false)))
});

// Pending events, as a JSON array (see `pods::Ev`).
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeEvents(env) -> jstring {
    let json = with_core(|c| (serde_json::to_string(&c.buds.take_events()).unwrap_or_else(|_| "[]".into()), false));
    jstr(&env, json)
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeBuds(env) -> jstring {
    let json = with_core(|c| (serde_json::to_string(&c.buds.view()).unwrap_or_default(), false));
    jstr(&env, json)
});

// Merge settings from a JSON object (unknown keys ignored; see `pods::Config`).
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeConfig(env, json: JString<'l>) -> () {
    let json = jstring_arg(&mut env, &json);
    with_core(|c| {
        let mut merged = serde_json::to_value(&c.buds.config).unwrap_or_default();
        if let (Some(m), Ok(serde_json::Value::Object(new))) = (merged.as_object_mut(), serde_json::from_str(&json)) {
            m.extend(new);
        }
        let changed = match serde_json::from_value(merged) {
            Ok(cfg) => {
                c.buds.config = cfg;
                true
            }
            Err(_) => false,
        };
        ((), changed)
    })
});

// Change an AAP setting the buds reported; returns the packet to send (or null).
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeSetting(env, id: jint, d1: jint, d2: jint) -> jbyteArray {
    let packet = with_core(|c| (c.buds.set_setting(id as u8, d1 as u8, d2 as u8), false));
    packet.map_or(std::ptr::null_mut(), |p| jbytes(&env, &p))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAnimLoad(env, json: JString<'l>) -> jboolean {
    let json = jstring_arg(&mut env, &json);
    jbool(with_core(|c| (c.load_anim(&json), false)))
});

// Advance the animation one frame; true if the frame changed.
jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAnimStep(env, now_ms: jlong) -> jboolean {
    jbool(with_core(|c| (c.anim.as_mut().is_some_and(|p| p.step(now_ms)), false)))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAnimBusy(env) -> jboolean {
    jbool(with_core(|c| (c.anim.as_ref().is_some_and(anim::Player::busy), false)))
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAnimFrame(env) -> jstring {
    match with_core(|c| (c.anim.as_ref().and_then(anim::Player::frame), false)) {
        Some(f) => jstr(&env, f),
        None => std::ptr::null_mut(),
    }
});

jni_fn!(Java_com_smackanoodle_airpodscover_Core_nativeAnimFps(env) -> jint {
    with_core(|c| (c.anim.as_ref().map_or(30, |p| p.fps as jint), false))
});

#[cfg(test)]
mod tests {
    use super::*;

    const MANIFEST: &str = include_str!("../../app/src/main/assets/frames/animation.json");

    #[test]
    fn link_drives_animation() {
        let mut c = Core::default();
        assert!(c.load_anim(MANIFEST));
        c.buds.paired = true;
        c.on_link(true, 0);
        assert!(c.anim.as_ref().unwrap().busy());
        let mut now = 0;
        while c.anim.as_ref().unwrap().busy() {
            now += 33;
            c.anim.as_mut().unwrap().step(now);
        }
        assert_eq!(c.anim.as_ref().unwrap().pose(), Some("in"));
        c.on_link(false, now);
        assert_eq!(c.anim.as_ref().unwrap().goal(), "closed");
    }

    #[test]
    fn repeated_adverts_are_not_changes() {
        let mut c = Core::default();
        // Rep case: L30 R60 C30, case charging, both in the case.
        let adv = [0x07, 0x19, 0x01, 0x02, 0x20, 0x75, 0x63, 0x63, 0x01, 0x00, 0x00, 0x5e];
        let first = c.on_advert(&adv, "00:11:22:33:44:55", -50, 1_000);
        assert!(first, "a new case is a change");
        c.buds.take_events();
        assert!(!c.on_advert(&adv, "00:11:22:33:44:55", -50, 2_000), "same advert again is not");
        // A different level is.
        let mut more = adv;
        more[6] = 0x64; // case nibble 3 -> 4 (40 %)
        assert!(c.on_advert(&more, "00:11:22:33:44:55", -50, 3_000));
    }

    #[test]
    fn old_state_file_still_loads() {
        let dir = std::env::temp_dir().join(format!("podcore-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("state.json");
        let mut old = State::default();
        old.set_level(42, 0);
        std::fs::write(&path, serde_json::to_string(&old).unwrap()).unwrap();
        let c = Core::load(path.clone());
        assert_eq!(c.tracker.last.as_ref().map(|r| r.case_pct), Some(42));
        c.save();
        let again = Core::load(path);
        assert_eq!(again.tracker.last.as_ref().map(|r| r.case_pct), Some(42));
        assert!(again.buds.config.popup);
        let _ = std::fs::remove_dir_all(dir);
    }
}
