//! Apple "proximity pairing" BLE adverts (manufacturer 0x004C, type 0x07).
//!
//! Same layout as AirPods Manager's `decode_proximity` (OpenPods/MaterialPods layout):
//! `[0]=0x07 [1]=len [2]=prefix [3..5]=model [5]=status [6]=pod levels
//!  [7]=charge flags (hi nibble) | case level (lo nibble)`
//! Android's `ScanRecord.getManufacturerSpecificData(0x004C)` already strips the company id.

use serde::{Deserialize, Serialize};

pub const APPLE_CID: u16 = 0x004C;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Status {
    pub model: u16,
    pub left: Option<u8>,
    pub right: Option<u8>,
    pub case: Option<u8>,
    pub left_charging: bool,
    pub right_charging: bool,
    pub case_charging: bool,
    pub both_in_case: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Message {
    Status(Status),
    /// Reps send a short `07 0F 00 <model> <address>` as the lid shuts.
    LidClosed,
}

fn nibble_pct(n: u8) -> Option<u8> {
    (n <= 10).then_some(n * 10)
}

pub fn decode(data: &[u8]) -> Option<Message> {
    if data.len() < 3 || data[0] != 0x07 {
        return None;
    }
    if data[2] == 0x00 {
        return Some(Message::LidClosed);
    }
    if data.len() < 9 || data[1] < 0x19 || data[2] != 0x01 {
        return None;
    }
    let model = u16::from_be_bytes([data[3], data[4]]);
    let (status, pods, flags_case) = (data[5], data[6], data[7]);
    // 0x20 set: the broadcasting ("primary") bud is the left one.
    let flipped = status & 0x20 == 0;
    let (hi, lo) = (pods >> 4, pods & 0x0F);
    let (left, right) = if flipped { (hi, lo) } else { (lo, hi) };
    let (flags, case) = (flags_case >> 4, flags_case & 0x0F);
    let left_charging = flags & if flipped { 0b10 } else { 0b01 } != 0;
    let right_charging = flags & if flipped { 0b01 } else { 0b10 } != 0;
    Some(Message::Status(Status {
        model,
        left: nibble_pct(left),
        right: nibble_pct(right),
        case: nibble_pct(case),
        left_charging,
        right_charging,
        case_charging: flags & 0b100 != 0,
        both_in_case: status & 0x04 != 0 || (left_charging && right_charging),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(status: u8, pods: u8, flags_case: u8) -> Vec<u8> {
        let mut v = vec![0x07, 0x19, 0x01, 0x02, 0x20, status, pods, flags_case, 0x00];
        v.resize(27, 0);
        v
    }

    #[test]
    fn stuck_rep_values() {
        // The 75 63 63 bytes the reps got stuck on: L30 R60 C30, all charging.
        let Some(Message::Status(s)) = decode(&frame(0x75, 0x63, 0x73)) else { panic!() };
        assert_eq!((s.left, s.right, s.case), (Some(30), Some(60), Some(30)));
        assert!(s.case_charging && s.left_charging && s.right_charging);
    }

    #[test]
    fn unknown_case_level() {
        let Some(Message::Status(s)) = decode(&frame(0x55, 0xAA, 0x0F)) else { panic!() };
        assert_eq!(s.case, None);
        assert!(!s.case_charging);
    }

    #[test]
    fn lid_closed_and_junk() {
        assert_eq!(decode(&[0x07, 0x0F, 0x00, 0x02, 0x20]), Some(Message::LidClosed));
        assert_eq!(decode(&[0x10, 0x05, 0x01]), None);
        assert_eq!(decode(&[0x07]), None);
    }
}
