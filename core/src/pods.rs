//! The buds' live state: lid, levels, ears, in-case per bud, noise control, settings.
//! Ported from the Decky plugin's airpodsd.py, adapted to Android's events (a classic
//! link coming up means the lid opened; it going down means the lid shut).
//!
//! Rules carried over from AirPods Manager, learned on Airoha reps:
//! - AAP battery status is the reliable in-case signal: charging or "not connected" =
//!   in the case, discharging = out. A charging bud is never shown as in an ear.
//! - The ear message lists the primary bud first; the primary is the first bud in the
//!   battery message.
//! - Last real AAP levels are remembered (per device) and win over advert values.

use crate::aap::{self, Event, PartStatus};
use crate::advert::Status;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// No adverts for this long, and no link: the case is closed.
pub const CASE_GAP_MS: i64 = 12_000;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    /// Show the popup when the case opens.
    pub popup: bool,
    /// Warn when a bud drops to this %.
    pub low_battery: u8,
    /// Without per-bud information: seconds on the open lid before both buds come out.
    pub lid_hold_s: f32,
    /// Pause media when a worn bud leaves the ear.
    pub pause_on_ear_out: bool,
    pub pause_delay_s: f32,
    /// Lower the volume while conversation awareness hears you talk...
    pub ca_duck: bool,
    /// ...to this % of the current volume.
    pub ca_level: u8,
    /// Adverts weaker than this are other people's AirPods.
    pub rssi_threshold: i32,
    /// The buds' classic address; picked automatically when empty.
    pub device_mac: String,
    /// Open the full-screen charging view when the case starts drawing power.
    pub open_charging_screen: bool,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            popup: true,
            low_battery: 20,
            lid_hold_s: 1.5,
            pause_on_ear_out: false,
            pause_delay_s: 2.5,
            ca_duck: true,
            ca_level: 30,
            rssi_threshold: -70,
            device_mac: String::new(),
            open_charging_screen: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Level {
    pub pct: u8,
    pub charging: bool,
}

/// Remembered real (AAP) levels for one device.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Known {
    pub left: Option<Level>,
    pub right: Option<Level>,
    pub case: Option<Level>,
}

/// Something the Android side should act on.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Ev {
    CaseOpened { needs_pairing: bool },
    CaseClosed,
    LowBattery { side: &'static str, level: u8 },
    /// Lower (to `level` % of the current volume) or restore the music volume.
    Duck { on: bool, level: u8 },
    PauseMedia,
    /// Bytes to write to the AAP socket.
    Send { packet: Vec<u8> },
}

#[derive(Debug, Clone, Default)]
struct Live {
    case_open: bool,
    last_advert_ms: i64,
    /// Our buds' classic link is up.
    linked: bool,
    aap_live: bool,
    left: Option<Level>,
    right: Option<Level>,
    case: Option<Level>,
    exact: bool,
    model: Option<u16>,
    advert_addr: Option<String>,
    /// From adverts, before AAP: both buds in the case?
    advert_in_case: Option<bool>,
    in_case: [Option<bool>; 2],
    ear: [Option<bool>; 2],
    primary_left: bool,
    last_ear: Option<(u8, u8)>,
    noise: Option<u8>,
    settings: BTreeMap<u8, (u8, u8)>,
    info: Option<Vec<String>>,
    features_sent: bool,
    notified_low: [bool; 2],
    ducked: bool,
    pause_at: Option<i64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Buds {
    #[serde(default)]
    pub config: Config,
    /// Remembered levels per device address.
    #[serde(default)]
    pub known: BTreeMap<String, Known>,
    /// Bonded devices the Android side knows speak AAP (it fills this in).
    #[serde(skip)]
    pub paired: bool,
    /// Classic addresses of every bonded AAP device (upper case).
    #[serde(skip)]
    pub bonded: Vec<String>,
    #[serde(skip)]
    live: Live,
    #[serde(skip)]
    events: Vec<Ev>,
}

#[derive(Debug, Clone, Serialize)]
pub struct Bud {
    pub pct: Option<u8>,
    pub charging: bool,
    pub in_ear: Option<bool>,
    pub in_case: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct View {
    pub case_open: bool,
    pub linked: bool,
    pub aap: bool,
    pub paired: bool,
    pub needs_pairing: bool,
    pub model: Option<&'static str>,
    pub advert_addr: Option<String>,
    pub left: Bud,
    pub right: Bud,
    pub case: Option<Level>,
    pub exact: bool,
    /// [left out, right out], once known.
    pub buds_out: Option<[bool; 2]>,
    pub noise: Option<u8>,
    pub settings: BTreeMap<String, [u8; 2]>,
    pub info: Option<Vec<String>>,
    pub config: Config,
}

pub fn model_name(id: u16) -> Option<&'static str> {
    Some(match id {
        0x0220 => "AirPods (1st gen)",
        0x0F20 => "AirPods (2nd gen)",
        0x1320 => "AirPods (3rd gen)",
        0x1920 => "AirPods 4",
        0x1B20 => "AirPods 4 (ANC)",
        0x0E20 => "AirPods Pro",
        0x1420 => "AirPods Pro 2",
        0x2420 => "AirPods Pro 2 (USB-C)",
        0x0A20 => "AirPods Max",
        0x1F20 => "AirPods Max (USB-C)",
        0x2720 => "AirPods Pro 3",
        _ => return None,
    })
}

impl Buds {
    pub fn has_events(&self) -> bool {
        !self.events.is_empty()
    }

    pub fn take_events(&mut self) -> Vec<Ev> {
        std::mem::take(&mut self.events)
    }

    pub fn case_open(&self) -> bool {
        self.live.case_open
    }

    pub fn aap_live(&self) -> bool {
        self.live.aap_live
    }

    fn known_mut(&mut self) -> Option<&mut Known> {
        let mac = self.config.device_mac.to_uppercase();
        (!mac.is_empty()).then(|| self.known.entry(mac).or_default())
    }

    fn open(&mut self) {
        if !self.live.case_open {
            self.live.case_open = true;
            let needs_pairing = self.needs_pairing();
            self.events.push(Ev::CaseOpened { needs_pairing });
        }
    }

    /// A case is advertising that isn't bonded here. Reps advertise with their classic
    /// address, so it can be compared; our own connected buds never need pairing.
    fn needs_pairing(&self) -> bool {
        match &self.live.advert_addr {
            Some(a) if !self.live.linked => !self.bonded.iter().any(|b| b.eq_ignore_ascii_case(a)),
            _ => false,
        }
    }

    fn close(&mut self) {
        if self.live.case_open {
            self.live.case_open = false;
            self.live.in_case = [None, None];
            self.live.advert_in_case = None;
            self.events.push(Ev::CaseClosed);
        }
    }

    /// Show remembered real levels when nothing better is live.
    fn apply_known(&mut self) {
        let Some(k) = self.known.get(&self.config.device_mac.to_uppercase()).cloned() else { return };
        if !self.live.aap_live || self.live.left.is_none() {
            self.live.left = k.left.or(self.live.left);
        }
        if !self.live.aap_live || self.live.right.is_none() {
            self.live.right = k.right.or(self.live.right);
        }
        if !self.live.aap_live || self.live.case.is_none() {
            self.live.case = k.case.or(self.live.case);
        }
    }

    pub fn on_advert(&mut self, st: &Status, addr: &str, rssi: i32, now_ms: i64) {
        let mine = !self.config.device_mac.is_empty() && addr.eq_ignore_ascii_case(&self.config.device_mac);
        if !mine && rssi < self.config.rssi_threshold {
            return;
        }
        self.live.last_advert_ms = now_ms;
        self.live.model = Some(st.model);
        self.live.advert_addr = Some(addr.to_uppercase());
        if !self.live.aap_live {
            let lvl = |p: Option<u8>, c: bool| p.map(|pct| Level { pct, charging: c });
            self.live.left = lvl(st.left, st.left_charging);
            self.live.right = lvl(st.right, st.right_charging);
            self.live.case = lvl(st.case, st.case_charging);
            self.live.exact = false;
            self.live.advert_in_case = Some(st.both_in_case);
            self.apply_known();
        }
        self.open();
        self.check_low();
    }

    /// Reps send a short packet as the lid shuts.
    pub fn on_lid_closed(&mut self) {
        if !self.live.linked {
            self.close();
        }
    }

    /// Our buds' classic link came up (lid opened) or went down (lid shut, or out of range).
    pub fn on_link(&mut self, up: bool, now_ms: i64) {
        self.live.linked = up;
        if up {
            self.live.last_advert_ms = now_ms;
            self.apply_known();
            self.open();
        } else {
            self.on_aap_state(false);
            self.close();
        }
    }

    pub fn on_aap_state(&mut self, live: bool) {
        self.live.aap_live = live;
        if !live {
            self.live.ear = [None, None];
            self.live.in_case = [None, None];
            self.live.noise = None;
            self.live.settings.clear();
            self.live.info = None;
            self.live.features_sent = false;
            self.live.pause_at = None;
            if self.live.ducked {
                self.live.ducked = false;
                self.events.push(Ev::Duck { on: false, level: 100 });
            }
        }
    }

    pub fn on_aap(&mut self, e: &Event, now_ms: i64) {
        if !self.live.aap_live {
            self.on_aap_state(true);
        }
        match e {
            Event::Battery { battery, primary_left } => {
                if let Some(p) = primary_left {
                    self.live.primary_left = *p;
                }
                let lvl = |p: Option<aap::Part>| {
                    p.filter(|p| p.status != PartStatus::Absent)
                        .map(|p| Level { pct: p.level, charging: p.status == PartStatus::Charging })
                };
                let (l, r, c) = (lvl(battery.left), lvl(battery.right), lvl(battery.case));
                // 0x02 discharging = out of the case; charging or absent = in it.
                let in_case = |p: Option<aap::Part>| p.map(|p| p.status != PartStatus::Discharging);
                self.live.in_case = [in_case(battery.left), in_case(battery.right)];
                if let Some(k) = self.known_mut() {
                    k.left = l.or(k.left);
                    k.right = r.or(k.right);
                    k.case = c.or(k.case);
                }
                self.live.left = l;
                self.live.right = r;
                self.live.case = c;
                self.live.exact = true;
                self.apply_known(); // parts AAP lists as "not connected": last real level
                self.check_low();
                if let Some((p, s)) = self.live.last_ear {
                    self.on_ear(p, s, now_ms);
                }
            }
            Event::Ear { primary, secondary } => {
                self.live.last_ear = Some((*primary, *secondary));
                self.on_ear(*primary, *secondary, now_ms);
            }
            Event::Setting { id, d1, d2 } => {
                if *id == aap::NOISE {
                    self.live.noise = Some(*d1);
                } else {
                    if !self.live.features_sent {
                        // Real AirPods: unlock adaptive transparency / conversation awareness.
                        self.live.features_sent = true;
                        self.events.push(Ev::Send { packet: aap::FEATURES.to_vec() });
                    }
                    self.live.settings.insert(*id, (*d1, *d2));
                }
            }
            Event::Info(f) => self.live.info = Some(f.clone()),
            Event::Speech(level) => self.on_speech(*level),
        }
    }

    fn on_ear(&mut self, primary: u8, secondary: u8, now_ms: i64) {
        let (l, r) = if self.live.primary_left { (primary, secondary) } else { (secondary, primary) };
        let in_case = [
            self.live.in_case[0].unwrap_or(false) || l == 2,
            self.live.in_case[1].unwrap_or(false) || r == 2,
        ];
        // A bud in the case can't be in an ear, whatever its sensor says.
        let ear = [l == 0 && !in_case[0], r == 0 && !in_case[1]];
        let was = self.live.ear;
        self.live.ear = [Some(ear[0]), Some(ear[1])];
        if self.config.pause_on_ear_out {
            let left_ear = (0..2).any(|i| was[i] == Some(true) && !ear[i] && !in_case[i]);
            if left_ear && self.live.pause_at.is_none() {
                self.live.pause_at = Some(now_ms + (self.config.pause_delay_s * 1000.0) as i64);
            } else if ear.iter().any(|e| *e) && !left_ear {
                // Back in (both again worn), or a bud went in the case: no pause.
                let all_worn_or_cased = (0..2).all(|i| ear[i] || in_case[i]);
                if all_worn_or_cased {
                    self.live.pause_at = None;
                }
            }
        }
    }

    fn on_speech(&mut self, level: u8) {
        let ca_on = self.live.settings.get(&0x28).is_some_and(|v| v.0 == 1);
        if !self.config.ca_duck || !ca_on {
            return;
        }
        if level <= 2 && !self.live.ducked {
            self.live.ducked = true;
            self.events.push(Ev::Duck { on: true, level: self.config.ca_level });
        } else if level >= 3 && self.live.ducked {
            self.live.ducked = false;
            self.events.push(Ev::Duck { on: false, level: 100 });
        }
    }

    fn check_low(&mut self) {
        let low = self.config.low_battery;
        for (i, side, lv) in [(0, "Left", self.live.left), (1, "Right", self.live.right)] {
            let Some(lv) = lv else { continue };
            if lv.pct <= low && !lv.charging {
                if !self.live.notified_low[i] {
                    self.live.notified_low[i] = true;
                    self.events.push(Ev::LowBattery { side, level: lv.pct });
                }
            } else if lv.pct > low.saturating_add(5) || lv.charging {
                self.live.notified_low[i] = false;
            }
        }
    }

    /// Call every second or so while the case may be open.
    pub fn tick(&mut self, now_ms: i64) {
        if self.live.case_open && !self.live.linked && now_ms - self.live.last_advert_ms > CASE_GAP_MS {
            self.close();
        }
        if let Some(t) = self.live.pause_at {
            if now_ms >= t {
                self.live.pause_at = None;
                // Still out of an ear, and not put back in the case?
                let still_out = (0..2).any(|i| self.live.ear[i] == Some(false) && self.live.in_case[i] != Some(true));
                if still_out {
                    self.events.push(Ev::PauseMedia);
                }
            }
        }
    }

    pub fn wants_tick(&self) -> bool {
        (self.live.case_open && !self.live.linked) || self.live.pause_at.is_some()
    }

    /// Apply a setting the user changed (only ones the buds reported). Bytes to send, if any.
    pub fn set_setting(&mut self, id: u8, d1: u8, d2: u8) -> Option<Vec<u8>> {
        if !self.live.aap_live {
            return None;
        }
        if id == aap::NOISE {
            self.live.noise?;
            self.live.noise = Some(d1);
        } else {
            self.live.settings.get(&id)?;
            self.live.settings.insert(id, (d1, d2)); // the buds echo it back to confirm
        }
        Some(aap::set_control(id, d1, d2).to_vec())
    }

    /// Which buds are out of the case, once AAP has said.
    pub fn buds_out(&self) -> Option<[bool; 2]> {
        match self.live.in_case {
            [Some(l), Some(r)] => Some([!l, !r]),
            _ => None,
        }
    }

    pub fn view(&self) -> View {
        let bud = |lv: Option<Level>, i: usize| Bud {
            pct: lv.map(|l| l.pct),
            charging: lv.is_some_and(|l| l.charging),
            in_ear: self.live.ear[i],
            in_case: self.live.in_case[i].or(self.live.advert_in_case),
        };
        View {
            case_open: self.live.case_open,
            linked: self.live.linked,
            aap: self.live.aap_live,
            paired: self.paired,
            needs_pairing: self.live.case_open && self.needs_pairing(),
            model: self.live.model.and_then(model_name),
            advert_addr: self.live.advert_addr.clone(),
            left: bud(self.live.left, 0),
            right: bud(self.live.right, 1),
            case: self.live.case,
            exact: self.live.exact,
            buds_out: self.buds_out(),
            noise: self.live.noise,
            settings: self.live.settings.iter().map(|(k, v)| (format!("{k:02x}"), [v.0, v.1])).collect(),
            info: self.live.info.clone(),
            config: self.config.clone(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::aap::{Battery, Part};

    fn part(level: u8, status: PartStatus) -> Option<Part> {
        Some(Part { level, status })
    }

    fn battery(l: PartStatus, r: PartStatus) -> Event {
        Event::Battery {
            battery: Battery {
                left: part(80, l),
                right: part(70, r),
                case: part(90, PartStatus::Charging),
            },
            primary_left: Some(false),
        }
    }

    fn buds() -> Buds {
        let mut b = Buds { paired: true, bonded: vec!["00:11:22:33:44:55".into()], ..Default::default() };
        b.config.device_mac = "00:11:22:33:44:55".into();
        b
    }

    #[test]
    fn lid_and_bud_states() {
        let mut b = buds();
        b.on_link(true, 0);
        assert_eq!(b.take_events(), vec![Ev::CaseOpened { needs_pairing: false }]);
        b.on_aap(&battery(PartStatus::Charging, PartStatus::Charging), 100);
        assert_eq!(b.buds_out(), Some([false, false]));
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Charging), 200);
        assert_eq!(b.buds_out(), Some([true, false]));
        let v = b.view();
        assert_eq!((v.left.pct, v.case.map(|c| c.pct), v.exact), (Some(80), Some(90), true));
        b.on_link(false, 300);
        assert_eq!(b.take_events(), vec![Ev::CaseClosed]);
        // Remembered levels show when the case opens again.
        b.on_link(true, 400);
        assert_eq!(b.view().left.pct, Some(80));
    }

    #[test]
    fn ear_order_and_charging_overrides_ear() {
        let mut b = buds();
        b.on_link(true, 0);
        // Primary is the right bud (primary_left false): ear (primary=0 in, secondary=1 out).
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Discharging), 0);
        b.on_aap(&Event::Ear { primary: 0, secondary: 1 }, 0);
        let v = b.view();
        assert_eq!((v.left.in_ear, v.right.in_ear), (Some(false), Some(true)));
        // Right goes in the case (charging) while its sensor still says "in ear".
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Charging), 10);
        assert_eq!(b.view().right.in_ear, Some(false));
    }

    #[test]
    fn pause_after_delay_unless_back_in_case() {
        let mut b = buds();
        b.config.pause_on_ear_out = true;
        b.on_link(true, 0);
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Discharging), 0);
        b.on_aap(&Event::Ear { primary: 0, secondary: 0 }, 0);
        b.on_aap(&Event::Ear { primary: 0, secondary: 1 }, 1000);
        b.tick(3600);
        assert!(b.take_events().contains(&Ev::PauseMedia));
        // Taken out, then put back in the case before the delay: no pause.
        b.on_aap(&Event::Ear { primary: 0, secondary: 0 }, 4000);
        b.on_aap(&Event::Ear { primary: 0, secondary: 1 }, 5000);
        b.on_aap(&battery(PartStatus::Charging, PartStatus::Discharging), 5500);
        b.tick(8000);
        assert!(!b.take_events().contains(&Ev::PauseMedia));
    }

    #[test]
    fn low_battery_once_and_ducking() {
        let mut b = buds();
        b.config.low_battery = 85;
        b.on_link(true, 0);
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Charging), 0);
        b.on_aap(&battery(PartStatus::Discharging, PartStatus::Charging), 10);
        let lows: Vec<_> = b.take_events().into_iter().filter(|e| matches!(e, Ev::LowBattery { .. })).collect();
        assert_eq!(lows, vec![Ev::LowBattery { side: "Left", level: 80 }]);
        // Conversation awareness reported on: ducks while talking, then restores.
        b.on_aap(&Event::Setting { id: 0x28, d1: 1, d2: 0 }, 20);
        assert!(b.take_events().iter().any(|e| matches!(e, Ev::Send { .. })));
        b.on_aap(&Event::Speech(1), 30);
        b.on_aap(&Event::Speech(4), 40);
        assert_eq!(b.take_events(), vec![Ev::Duck { on: true, level: 30 }, Ev::Duck { on: false, level: 100 }]);
        // Only reported settings can be set.
        assert!(b.set_setting(0x99, 1, 0).is_none());
        assert!(b.set_setting(0x28, 2, 0).is_some());
    }

    #[test]
    fn unpaired_case_and_rssi() {
        let mut b = Buds::default();
        let st = Status {
            model: 0x0220,
            left: Some(100),
            right: Some(100),
            case: Some(50),
            left_charging: true,
            right_charging: true,
            case_charging: false,
            both_in_case: true,
        };
        b.on_advert(&st, "11:22:33:44:55:66", -90, 0);
        assert!(!b.case_open());
        b.bonded = vec!["AA:BB:CC:DD:EE:FF".into()]; // other AirPods are bonded, not this case
        b.paired = true;
        b.on_advert(&st, "11:22:33:44:55:66", -50, 0);
        assert_eq!(b.take_events(), vec![Ev::CaseOpened { needs_pairing: true }]);
        assert!(b.view().needs_pairing);
        b.tick(CASE_GAP_MS + 1);
        assert_eq!(b.take_events(), vec![Ev::CaseClosed]);
    }
}
