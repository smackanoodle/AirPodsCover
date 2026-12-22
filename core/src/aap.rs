//! Apple Accessory Protocol (AAP) over classic L2CAP PSM 0x1001: exact battery levels.
//!
//! Same packets AirPods Manager uses. The buds answer only while connected, which
//! means while the lid is open; that's enough to anchor the estimate exactly.

/// Sent first, to open the AAP session.
pub const HANDSHAKE: [u8; 16] = [0x00, 0x00, 0x04, 0x00, 0x01, 0x00, 0x02, 0x00, 0, 0, 0, 0, 0, 0, 0, 0];
/// Then this, to ask for every notification (battery among them).
pub const NOTIFY_ALL: [u8; 10] = [0x04, 0x00, 0x04, 0x00, 0x0F, 0x00, 0xFF, 0xFF, 0xFE, 0xFF];
/// Unlocks adaptive transparency and conversation awareness during playback on newer
/// AirPods. Only sent to buds that report settings beyond noise control (reps don't).
pub const FEATURES: [u8; 14] = [0x04, 0x00, 0x04, 0x00, 0x4D, 0x00, 0xFF, 0, 0, 0, 0, 0, 0, 0];

/// Setting identifier for noise control (1 off, 2 noise cancellation, 3 transparency, 4 adaptive).
pub const NOISE: u8 = 0x0D;

/// Everything AirPods Cover understands from the buds.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Event {
    /// Levels; `primary_left` says which bud the ear message lists first.
    Battery { battery: Battery, primary_left: Option<bool> },
    /// Ear status, primary bud first: 0 in ear, 1 out, 2 in case (real AirPods only).
    Ear { primary: u8, secondary: u8 },
    /// A control setting (op 0x09): identifier and up to two data bytes.
    Setting { id: u8, d1: u8, d2: u8 },
    /// Device info strings: name, model, manufacturer, serial, firmware...
    Info(Vec<String>),
    /// Conversation awareness: 1-2 wearer talking, 3+ stopped.
    Speech(u8),
}

/// Set a control setting (noise control is `NOISE`).
pub fn set_control(id: u8, d1: u8, d2: u8) -> [u8; 11] {
    [0x04, 0x00, 0x04, 0x00, 0x09, 0x00, id, d1, d2, 0x00, 0x00]
}

/// Parse any AAP notification this app uses.
pub fn parse(p: &[u8]) -> Option<Event> {
    if p.len() < 7 || p[..4] != [0x04, 0x00, 0x04, 0x00] {
        return None;
    }
    match p[4] {
        0x04 => {
            let count = usize::from(p[6]);
            let primary_left = p[7..]
                .as_chunks::<5>().0.iter()
                .take(count)
                .map(|c| c[0])
                .find(|k| *k == 0x02 || *k == 0x04)
                .map(|k| k == 0x04);
            parse_battery(p).map(|battery| Event::Battery { battery, primary_left })
        }
        0x06 if p.len() >= 8 => Some(Event::Ear { primary: p[6], secondary: p[7] }),
        0x09 if p.len() >= 8 => Some(Event::Setting { id: p[6], d1: p[7], d2: p.get(8).copied().unwrap_or(0) }),
        0x1D => {
            let fields: Vec<String> = p[6..]
                .split(|b| *b == 0)
                .map(|f| String::from_utf8_lossy(f).into_owned())
                .filter(|f| !f.is_empty() && f.chars().all(|c| !c.is_control()))
                .collect();
            (fields.len() >= 3).then_some(Event::Info(fields))
        }
        0x4B if p.len() >= 10 => Some(Event::Speech(p[9])),
        _ => None,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PartStatus {
    Charging,
    Discharging,
    /// Not connected (a bud out of reach, or a part that isn't reporting).
    Absent,
    Other(u8),
}

impl From<u8> for PartStatus {
    fn from(b: u8) -> Self {
        match b {
            0x01 => Self::Charging,
            0x02 => Self::Discharging,
            0x04 => Self::Absent,
            o => Self::Other(o),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Part {
    pub level: u8,
    pub status: PartStatus,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Battery {
    pub left: Option<Part>,
    pub right: Option<Part>,
    pub case: Option<Part>,
}

/// Parse an AAP battery notification (opcode 0x04). Other packets give None.
///
/// `04 00 04 00 04 00 <count>` then `count` x `<kind> 01 <level> <status> 01`,
/// kind 0x02 right, 0x04 left, 0x08 case.
pub fn parse_battery(p: &[u8]) -> Option<Battery> {
    if p.len() < 7 || p[..4] != [0x04, 0x00, 0x04, 0x00] || p[4] != 0x04 {
        return None;
    }
    let count = usize::from(p[6]);
    let mut b = Battery::default();
    for chunk in p[7..].as_chunks::<5>().0.iter().take(count) {
        let part = Part { level: chunk[2].min(100), status: chunk[3].into() };
        let slot = match chunk[0] {
            0x02 => &mut b.right,
            0x04 => &mut b.left,
            0x08 => &mut b.case,
            _ => continue,
        };
        *slot = Some(part);
    }
    (b != Battery::default()).then_some(b)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn battery_packet() {
        // Right 100 % charging (in case), left 67 % discharging, case 96 % charging.
        let p = [
            0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x03, //
            0x02, 0x01, 100, 0x01, 0x01, //
            0x04, 0x01, 67, 0x02, 0x01, //
            0x08, 0x01, 96, 0x01, 0x01,
        ];
        let b = parse_battery(&p).unwrap();
        assert_eq!(b.case, Some(Part { level: 96, status: PartStatus::Charging }));
        assert_eq!(b.left, Some(Part { level: 67, status: PartStatus::Discharging }));
        assert_eq!(b.right.unwrap().level, 100);
    }

    #[test]
    fn events() {
        let bat = [0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x02, 0x04, 0x01, 50, 0x02, 0x01, 0x02, 0x01, 60, 0x02, 0x01];
        let Some(Event::Battery { primary_left, .. }) = parse(&bat) else { panic!() };
        assert_eq!(primary_left, Some(true));
        assert_eq!(parse(&[0x04, 0x00, 0x04, 0x00, 0x06, 0x00, 0x00, 0x01]), Some(Event::Ear { primary: 0, secondary: 1 }));
        assert_eq!(
            parse(&[0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x02, 0x00]),
            Some(Event::Setting { id: 0x0D, d1: 2, d2: 0 })
        );
        let mut info = vec![0x04, 0x00, 0x04, 0x00, 0x1D, 0x00];
        info.extend_from_slice(b"AirPods\0A2032\0Apple Inc.\0SERIAL\0" );
        assert!(matches!(parse(&info), Some(Event::Info(f)) if f[0] == "AirPods" && f.len() == 4));
        assert_eq!(parse(&[0x04, 0x00, 0x04, 0x00, 0x4B, 0x00, 0x02, 0x00, 0x01, 0x01]), Some(Event::Speech(1)));
        assert_eq!(set_control(NOISE, 2, 0)[6..9], [0x0D, 2, 0]);
    }

    #[test]
    fn truncated_and_other_ops() {
        assert_eq!(parse_battery(&[0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x02, 0x08, 0x01]), None);
        assert_eq!(parse_battery(&[0x04, 0x00, 0x04, 0x00, 0x06, 0x00, 0x02, 0x00, 0x01]), None);
    }
}
