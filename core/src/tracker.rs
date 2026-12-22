//! Charging session state: the last real reading of the case, and the running estimate.
//!
//! The case sends nothing while its lid is shut, so the level shown during a session is
//! the last reading carried forward by [`ChargeModel`]. Opening the lid on the charger
//! gives a fresh reading (10 % steps), which re-anchors the estimate.
//!
//! Samsung's sticky `WIRELESS_POWER_SHARING_TX_EVENT` broadcast says whether PowerShare
//! is on and whether something is drawing power. That is the authority on whether a
//! session is running: a device connecting starts one, and disconnecting ends it.
//!
//! AAP (lid open, buds connected) gives exact 1 % levels. Once a phone has heard AAP from
//! the buds, their BLE adverts are no longer trusted for levels: off-brand buds can keep
//! broadcasting stale bytes for hours (these reps sat at case 30 % while AAP said 96 %).

use crate::aap::{Battery, PartStatus};
use crate::advert::{Message, Status};
use crate::estimate::ChargeModel;
use serde::{Deserialize, Serialize};

/// A reading older than this is shown as stale and not used to auto-start.
pub const STALE_MS: i64 = 30 * 60 * 1000;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Reading {
    pub case_pct: u8,
    pub left: Option<u8>,
    pub right: Option<u8>,
    pub buds_in_case: bool,
    pub case_charging: bool,
    pub at_ms: i64,
    pub manual: bool,
    /// From AAP (1 % steps) rather than an advert (10 % steps, sometimes stuck).
    #[serde(default)]
    pub exact: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Session {
    pub started_ms: i64,
    pub anchor_pct: f64,
    pub anchor_ms: i64,
    pub bud_deficit_wh: f64,
}

/// Last `tx_event` from Samsung's BatteryService, as seen on a Galaxy Z Flip 7:
/// 0x1 = PowerShare on, 0x2 = a device is drawing power (so 0x3 = sharing).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Tx {
    pub raw: i32,
    pub since_ms: i64,
}

impl Tx {
    pub fn enabled(self) -> bool {
        self.raw & 0x1 != 0
    }
    pub fn sharing(self) -> bool {
        self.raw & 0x2 != 0
    }
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct State {
    pub last: Option<Reading>,
    pub session: Option<Session>,
    pub lid_closed_ms: Option<i64>,
    #[serde(default)]
    pub tx: Option<Tx>,
    /// The buds have answered over AAP at least once; adverts then stop setting levels.
    #[serde(default)]
    pub aap_seen: bool,
    #[serde(default)]
    pub model: ChargeModel,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PowerShare {
    /// No broadcast seen (not a Samsung phone, or not yet).
    Unknown,
    Off,
    /// On, but nothing on the back is drawing power.
    Waiting,
    Sharing,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Phase {
    /// Nothing known about the case yet.
    Unknown,
    Idle,
    Charging,
    Full,
}

/// What the cover screen draws. Sent to Kotlin as JSON.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Snapshot {
    pub phase: Phase,
    pub case_pct: Option<f64>,
    pub estimated: bool,
    pub full_at_ms: Option<i64>,
    pub remaining_s: Option<i64>,
    pub reading_at_ms: Option<i64>,
    pub reading_manual: bool,
    pub reading_exact: bool,
    pub reading_stale: bool,
    pub buds: Option<(Option<u8>, Option<u8>)>,
    pub session_started_ms: Option<i64>,
    pub power_share: PowerShare,
    pub power_share_since_ms: Option<i64>,
    /// tx_event bits other than on/sharing (an unknown stop reason, e.g. heat).
    pub power_share_other_bits: i32,
}

impl State {
    fn session_pct(&self, s: &Session, now_ms: i64) -> f64 {
        let elapsed = (now_ms - s.anchor_ms).max(0) as f64 / 1000.0;
        self.model.pct_after(s.anchor_pct, s.bud_deficit_wh, elapsed)
    }

    /// Bud energy still owed at `now_ms`: what's left after the time already charged.
    fn remaining_bud_deficit(&self, s: &Session, now_ms: i64) -> f64 {
        let elapsed_h = (now_ms - s.anchor_ms).max(0) as f64 / 3_600_000.0;
        (s.bud_deficit_wh - elapsed_h * self.model.cc_watts).max(0.0)
    }

    fn anchor(&mut self, pct: f64, bud_deficit_wh: f64, now_ms: i64) {
        let started_ms = self.session.as_ref().map_or(now_ms, |s| s.started_ms);
        self.session = Some(Session { started_ms, anchor_pct: pct, anchor_ms: now_ms, bud_deficit_wh });
    }

    fn sharing(&self) -> bool {
        self.tx.is_some_and(Tx::sharing)
    }

    /// Feed Samsung's PowerShare `tx_event`. Returns true if anything changed.
    pub fn on_power_share(&mut self, raw: i32, now_ms: i64) -> bool {
        if self.tx.map(|t| t.raw) == Some(raw) {
            return false;
        }
        let was_sharing = self.sharing();
        self.tx = Some(Tx { raw, since_ms: now_ms });
        match (was_sharing, self.sharing()) {
            (false, true) => {
                self.start(now_ms);
            }
            (true, false) => self.stop(now_ms),
            // First event after a restart while a session was saved: trust the phone.
            (false, false) if self.session.is_some() => self.stop(now_ms),
            _ => {}
        }
        true
    }

    /// Feed manufacturer data from a scan. Returns true if anything changed.
    pub fn on_advert(&mut self, data: &[u8], now_ms: i64) -> bool {
        match crate::advert::decode(data) {
            Some(Message::LidClosed) => {
                self.lid_closed_ms = Some(now_ms);
                true
            }
            Some(Message::Status(st)) => self.on_status(st, now_ms),
            None => false,
        }
    }

    fn on_status(&mut self, st: Status, now_ms: i64) -> bool {
        if self.aap_seen {
            return false;
        }
        let Some(case_pct) = st.case else { return false };
        let reading = Reading {
            case_pct,
            left: st.left_charging.then_some(st.left).flatten(),
            right: st.right_charging.then_some(st.right).flatten(),
            buds_in_case: st.both_in_case,
            case_charging: st.case_charging,
            at_ms: now_ms,
            manual: false,
            exact: false,
        };
        let deficit = self.model.bud_deficit_wh(reading.left, reading.right);
        if st.case_charging {
            // The nibble is a 10 % step, so the real level is somewhere in [pct, pct+9].
            // Keep a running estimate that already lies in that band; otherwise snap to it.
            let reported = f64::from(case_pct);
            let pct = match &self.session {
                Some(s) => self.session_pct(s, now_ms).clamp(reported, (reported + 9.0).min(100.0)),
                None => reported,
            };
            self.anchor(pct, deficit, now_ms);
        } else if self.session.is_some() && !self.sharing() {
            // Lid opened and the case says it isn't charging: it's off the pad.
            // (PowerShare's own report wins when there is one; reps' bytes can get stuck.)
            self.session = None;
        }
        self.last = Some(reading);
        true
    }

    /// Feed a raw AAP packet. Returns true if anything changed.
    pub fn on_aap_packet(&mut self, packet: &[u8], now_ms: i64) -> bool {
        crate::aap::parse_battery(packet).is_some_and(|b| self.on_aap(b, now_ms))
    }

    /// An exact battery report from AAP.
    pub fn on_aap(&mut self, b: Battery, now_ms: i64) -> bool {
        self.aap_seen = true;
        let Some(case) = b.case.filter(|c| c.status != PartStatus::Absent) else { return true };
        // A bud that's charging is sitting in the case and will draw from the charge.
        let in_case = |p: Option<crate::aap::Part>| p.filter(|p| p.status == PartStatus::Charging).map(|p| p.level);
        let reading = Reading {
            case_pct: case.level,
            left: in_case(b.left),
            right: in_case(b.right),
            buds_in_case: in_case(b.left).is_some() && in_case(b.right).is_some(),
            case_charging: case.status == PartStatus::Charging,
            at_ms: now_ms,
            manual: false,
            exact: true,
        };
        let deficit = self.model.bud_deficit_wh(reading.left, reading.right);
        if self.session.is_some() || self.sharing() || reading.case_charging {
            self.anchor(f64::from(case.level), deficit, now_ms);
        }
        if !reading.case_charging && !self.sharing() && self.tx.is_none() {
            // No PowerShare reports to go on, and the case itself says it isn't charging.
            self.session = None;
        }
        self.last = Some(reading);
        true
    }

    /// The user corrected the level by hand.
    pub fn set_level(&mut self, pct: u8, now_ms: i64) {
        let pct = pct.min(100);
        let mut r = self.last.clone().unwrap_or(Reading {
            case_pct: pct,
            left: None,
            right: None,
            buds_in_case: true,
            case_charging: false,
            at_ms: now_ms,
            manual: true,
            exact: false,
        });
        r.case_pct = pct;
        r.at_ms = now_ms;
        r.manual = true;
        match self.session.clone() {
            Some(s) => {
                let deficit = self.remaining_bud_deficit(&s, now_ms);
                self.anchor(f64::from(pct), deficit, now_ms);
            }
            // Sharing with no level known yet: the user just supplied one.
            None if self.sharing() => self.anchor(f64::from(pct), 0.0, now_ms),
            None => {}
        }
        self.last = Some(r);
    }

    /// Start a session from the last reading. False if there is no reading to start from.
    pub fn start(&mut self, now_ms: i64) -> bool {
        if self.session.is_some() {
            return true;
        }
        let Some(r) = &self.last else { return false };
        let (pct, deficit) = (f64::from(r.case_pct), self.model.bud_deficit_wh(r.left, r.right));
        self.anchor(pct, deficit, now_ms);
        true
    }

    /// End the session; the estimate at this moment becomes the last reading.
    pub fn stop(&mut self, now_ms: i64) {
        if let Some(s) = self.session.take() {
            let pct = self.session_pct(&s, now_ms);
            if let Some(r) = &mut self.last {
                r.case_pct = pct.floor() as u8;
                r.at_ms = now_ms;
                r.manual = true;
                r.case_charging = false;
            }
        }
    }

    pub fn snapshot(&self, now_ms: i64) -> Snapshot {
        let reading_at_ms = self.last.as_ref().map(|r| r.at_ms);
        let reading_stale = reading_at_ms.is_some_and(|t| now_ms - t > STALE_MS);
        let base = Snapshot {
            phase: Phase::Unknown,
            case_pct: None,
            estimated: false,
            full_at_ms: None,
            remaining_s: None,
            reading_at_ms,
            reading_manual: self.last.as_ref().is_some_and(|r| r.manual),
            reading_exact: self.last.as_ref().is_some_and(|r| r.exact && !r.manual),
            reading_stale,
            buds: self.last.as_ref().map(|r| (r.left, r.right)),
            session_started_ms: self.session.as_ref().map(|s| s.started_ms),
            power_share: match self.tx {
                None => PowerShare::Unknown,
                Some(t) if t.sharing() => PowerShare::Sharing,
                Some(t) if t.enabled() => PowerShare::Waiting,
                Some(_) => PowerShare::Off,
            },
            power_share_since_ms: self.tx.map(|t| t.since_ms),
            power_share_other_bits: self.tx.map_or(0, |t| t.raw & !0x3),
        };
        if let Some(s) = &self.session {
            let pct = self.session_pct(s, now_ms);
            let total = self.model.secs_to_full(s.anchor_pct, s.bud_deficit_wh);
            let full_at_ms = s.anchor_ms + (total * 1000.0).round() as i64;
            let remaining_s = ((full_at_ms - now_ms) / 1000).max(0);
            return Snapshot {
                phase: if remaining_s == 0 { Phase::Full } else { Phase::Charging },
                case_pct: Some(pct),
                estimated: now_ms > s.anchor_ms,
                full_at_ms: Some(full_at_ms),
                remaining_s: Some(remaining_s),
                ..base
            };
        }
        if self.sharing() {
            // Charging, but no level to start from: open the lid once, or set it by hand.
            return Snapshot { phase: Phase::Charging, session_started_ms: self.tx.map(|t| t.since_ms), ..base };
        }
        match &self.last {
            Some(r) => Snapshot { phase: Phase::Idle, case_pct: Some(f64::from(r.case_pct)), ..base },
            None => base,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn status_frame(case_nibble: u8, charging: bool) -> Vec<u8> {
        let flags = if charging { 0x70 } else { 0x00 };
        let mut v = vec![0x07, 0x19, 0x01, 0x02, 0x20, 0x55, 0xAA, flags | case_nibble, 0x00];
        v.resize(27, 0);
        v
    }

    #[test]
    fn auto_start_and_finish() {
        let mut st = State::default();
        assert!(st.on_advert(&status_frame(5, true), 0));
        let snap = st.snapshot(0);
        assert_eq!(snap.phase, Phase::Charging);
        assert_eq!(snap.case_pct, Some(50.0));
        let full_at = snap.full_at_ms.unwrap();
        assert!(st.snapshot(full_at / 2).case_pct.unwrap() > 50.0);
        assert_eq!(st.snapshot(full_at + 1).phase, Phase::Full);
        assert_eq!(st.snapshot(full_at + 1).case_pct, Some(100.0));
    }

    #[test]
    fn reading_inside_band_keeps_estimate() {
        let mut st = State::default();
        st.on_advert(&status_frame(5, true), 0);
        let t = 10 * 60 * 1000;
        let est = st.snapshot(t).case_pct.unwrap(); // ~56.6 %, inside the 50-59 band
        st.on_advert(&status_frame(5, true), t);
        assert!((st.snapshot(t).case_pct.unwrap() - est).abs() < 1e-9);
        st.on_advert(&status_frame(7, true), t);
        assert_eq!(st.snapshot(t).case_pct, Some(70.0));
    }

    #[test]
    fn off_pad_ends_session_and_manual_start() {
        let mut st = State::default();
        assert!(!st.start(0));
        st.on_advert(&status_frame(5, true), 0);
        st.on_advert(&status_frame(6, false), 1000);
        assert_eq!(st.snapshot(1000).phase, Phase::Idle);
        assert!(st.start(2000));
        st.set_level(90, 3000);
        assert_eq!(st.snapshot(3000).case_pct, Some(90.0));
        st.stop(3000);
        assert_eq!(st.snapshot(3000).phase, Phase::Idle);
    }

    #[test]
    fn power_share_drives_sessions() {
        let mut st = State::default();
        assert!(st.on_power_share(0x1, 0));
        assert_eq!(st.snapshot(0).power_share, PowerShare::Waiting);
        // Sharing with nothing known: charging, level unknown.
        st.on_power_share(0x3, 1000);
        let snap = st.snapshot(1000);
        assert_eq!((snap.phase, snap.case_pct, snap.power_share), (Phase::Charging, None, PowerShare::Sharing));
        // A hand-set level starts the estimate.
        st.set_level(40, 2000);
        assert_eq!(st.snapshot(2000).case_pct, Some(40.0));
        // A stuck "not charging" advert doesn't end a session PowerShare vouches for.
        st.on_advert(&status_frame(4, false), 3000);
        assert_eq!(st.snapshot(3000).phase, Phase::Charging);
        // Repeats are no-ops; lifting the case off ends it.
        assert!(!st.on_power_share(0x3, 4000));
        st.on_power_share(0x1, 5000);
        assert_eq!(st.snapshot(5000).phase, Phase::Idle);
        // Back on: resumes from the carried-forward reading.
        st.on_power_share(0x3, 6000);
        assert_eq!(st.snapshot(6000).phase, Phase::Charging);
        assert!(st.snapshot(6000).case_pct.is_some());
        st.on_power_share(0x0, 7000);
        assert_eq!(st.snapshot(7000).power_share, PowerShare::Off);
    }

    #[test]
    fn saved_session_ends_if_phone_not_sharing() {
        let mut st = State::default();
        st.on_advert(&status_frame(5, true), 0);
        assert!(st.session.is_some());
        st.on_power_share(0x0, 1000);
        assert!(st.session.is_none());
    }

    fn aap(case: u8, case_status: u8) -> Vec<u8> {
        vec![
            0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x03, //
            0x02, 0x01, 100, 0x01, 0x01, 0x04, 0x01, 90, 0x01, 0x01, 0x08, 0x01, case, case_status, 0x01,
        ]
    }

    #[test]
    fn aap_overrides_stuck_adverts() {
        let mut st = State::default();
        st.on_power_share(0x3, 0);
        // The stuck advert says 30 %...
        st.on_advert(&status_frame(3, true), 1000);
        assert_eq!(st.snapshot(1000).case_pct, Some(30.0));
        // ...AAP says 96 %, exactly, and wins.
        assert!(st.on_aap_packet(&aap(96, 0x01), 2000));
        let snap = st.snapshot(2000);
        assert_eq!(snap.case_pct, Some(96.0));
        assert!(snap.reading_exact);
        // Buds in the case at 100 / 90 add to the time to full.
        assert!(st.session.as_ref().unwrap().bud_deficit_wh > 0.0);
        // Later stuck adverts are ignored.
        assert!(!st.on_advert(&status_frame(3, true), 3000));
        assert!(st.snapshot(3000).case_pct.unwrap() >= 96.0);
    }

    #[test]
    fn aap_without_power_share() {
        let mut st = State::default();
        st.on_aap_packet(&aap(50, 0x01), 0);
        assert_eq!(st.snapshot(0).phase, Phase::Charging);
        st.on_aap_packet(&aap(52, 0x02), 1000);
        assert_eq!(st.snapshot(1000).phase, Phase::Idle);
        assert_eq!(st.snapshot(1000).case_pct, Some(52.0));
    }

    #[test]
    fn state_round_trips() {
        let mut st = State::default();
        st.on_advert(&status_frame(3, true), 5);
        let back: State = serde_json::from_str(&serde_json::to_string(&st).unwrap()).unwrap();
        assert_eq!(back, st);
    }
}
