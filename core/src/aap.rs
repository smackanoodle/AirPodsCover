//! Apple Accessory Protocol (AAP) over classic L2CAP PSM 0x1001: exact battery levels.
//!
//! Same packets AirPods Manager uses. The buds answer only while connected, which
//! means while the lid is open; that's enough to anchor the estimate exactly.

/// Sent first, to open the AAP session.
pub const HANDSHAKE: [u8; 16] = [0x00, 0x00, 0x04, 0x00, 0x01, 0x00, 0x02, 0x00, 0, 0, 0, 0, 0, 0, 0, 0];
/// Then this, to ask for every notification (battery among them).
pub const NOTIFY_ALL: [u8; 10] = [0x04, 0x00, 0x04, 0x00, 0x0F, 0x00, 0xFF, 0xFF, 0xFE, 0xFF];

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
    for chunk in p[7..].chunks_exact(5).take(count) {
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
    fn truncated_and_other_ops() {
        assert_eq!(parse_battery(&[0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x02, 0x08, 0x01]), None);
        assert_eq!(parse_battery(&[0x04, 0x00, 0x04, 0x00, 0x06, 0x00, 0x02, 0x00, 0x01]), None);
    }
}
