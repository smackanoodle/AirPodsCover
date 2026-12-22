//! Conservative charge-time model for an AirPods (2nd gen) wireless case on
//! Samsung Wireless PowerShare through a MagSafe-style magnetic case.
//!
//! Numbers (all deliberately on the slow side):
//! - Case battery: 398 mAh / 1.52 Wh (Apple's rating for the AirPods 2 case).
//! - Each bud: 93 mWh.
//! - PowerShare sends up to 4.5 W. Phone-to-accessory Qi through a magnetic ring and a
//!   phone case typically loses 50-70 %, and the AirPods case also caps its own wireless
//!   intake, so 0.6 W actually reaching the battery is assumed up to 80 %.
//! - Lithium cells taper (CV phase) near full: 0.3 W assumed from 80 % to 100 %.
//!
//! That gives about 3 h from empty to full. Buds sitting in the case are topped up
//! first, before the case level rises (which is also the slower assumption).

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct ChargeModel {
    pub case_wh: f64,
    pub bud_wh: f64,
    pub cc_watts: f64,
    pub taper_from_pct: f64,
    pub taper_watts: f64,
}

impl Default for ChargeModel {
    fn default() -> Self {
        Self { case_wh: 1.52, bud_wh: 0.093, cc_watts: 0.6, taper_from_pct: 80.0, taper_watts: 0.3 }
    }
}

impl ChargeModel {
    fn wh_per_pct(&self) -> f64 {
        self.case_wh / 100.0
    }

    /// Energy still needed by buds in the case, from their reported levels.
    pub fn bud_deficit_wh(&self, left: Option<u8>, right: Option<u8>) -> f64 {
        [left, right]
            .iter()
            .map(|l| l.map_or(0.0, |p| (100.0 - f64::from(p.min(100))) / 100.0 * self.bud_wh))
            .sum()
    }

    fn bud_secs(&self, bud_deficit_wh: f64) -> f64 {
        bud_deficit_wh.max(0.0) / self.cc_watts * 3600.0
    }

    /// Seconds for the case to go from `from` % to `to` % (no buds).
    pub fn secs_between(&self, from: f64, to: f64) -> f64 {
        let (from, to) = (from.clamp(0.0, 100.0), to.clamp(0.0, 100.0));
        if to <= from {
            return 0.0;
        }
        let knee = self.taper_from_pct;
        let cc_pct = (to.min(knee) - from).max(0.0);
        let taper_pct = (to - from.max(knee)).max(0.0);
        let wh = self.wh_per_pct();
        (cc_pct * wh / self.cc_watts + taper_pct * wh / self.taper_watts) * 3600.0
    }

    pub fn secs_to_full(&self, from: f64, bud_deficit_wh: f64) -> f64 {
        self.bud_secs(bud_deficit_wh) + self.secs_between(from, 100.0)
    }

    /// Estimated case level after charging for `elapsed_s` seconds.
    pub fn pct_after(&self, from: f64, bud_deficit_wh: f64, elapsed_s: f64) -> f64 {
        let mut t = elapsed_s - self.bud_secs(bud_deficit_wh);
        let mut pct = from.clamp(0.0, 100.0);
        if t <= 0.0 {
            return pct;
        }
        let wh = self.wh_per_pct();
        if pct < self.taper_from_pct {
            let need = self.secs_between(pct, self.taper_from_pct);
            if t < need {
                return pct + t / 3600.0 * self.cc_watts / wh;
            }
            t -= need;
            pct = self.taper_from_pct;
        }
        (pct + t / 3600.0 * self.taper_watts / wh).min(100.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_to_full_is_about_three_hours() {
        let m = ChargeModel::default();
        let h = m.secs_to_full(0.0, 0.0) / 3600.0;
        assert!((h - 3.03).abs() < 0.05, "{h}");
    }

    #[test]
    fn pct_after_inverts_secs_between() {
        let m = ChargeModel::default();
        for from in [0.0, 30.0, 79.0, 85.0] {
            for to in [50.0, 80.0, 95.0, 100.0] {
                if to <= from {
                    continue;
                }
                let t = m.secs_between(from, to);
                assert!((m.pct_after(from, 0.0, t) - to).abs() < 1e-6, "{from}->{to}");
            }
        }
    }

    #[test]
    fn buds_go_first() {
        let m = ChargeModel::default();
        let d = m.bud_deficit_wh(Some(50), Some(50));
        assert!((d - 0.093).abs() < 1e-9);
        assert_eq!(m.pct_after(40.0, d, 60.0), 40.0);
        assert!(m.secs_to_full(40.0, d) > m.secs_to_full(40.0, 0.0));
    }
}
