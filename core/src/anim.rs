//! The case animation: poses joined by rendered clips (assets/frames/animation.json).
//!
//! Poses: closed (lid shut, buds in), in (lid open, buds in), left / right (only that bud
//! out), both. The player walks the shortest chain of clips to the target pose, forwards
//! or backwards, and turns around mid-clip when the target changes. Ported from the
//! Decky plugin's animation.ts; the UI only ticks it at `fps` and draws `frame()`.

use serde::Deserialize;
use std::collections::BTreeMap;

const OUT_POSES: [&str; 3] = ["left", "right", "both"];
const INF: u32 = u32::MAX / 4;

#[derive(Deserialize)]
struct ClipMeta {
    dir: String,
    from: i32,
    to: i32,
    a: String,
    b: String,
}

#[derive(Deserialize)]
struct Manifest {
    #[serde(default = "default_fps")]
    fps: u32,
    clips: BTreeMap<String, ClipMeta>,
}

fn default_fps() -> u32 {
    30
}

#[derive(Debug, Clone)]
struct Clip {
    dir: String,
    from: i32,
    step: i32,
    len: usize,
    a: usize,
    b: usize,
}

#[derive(Debug, Default)]
pub struct Player {
    clips: Vec<Clip>,
    poses: Vec<String>,
    dist: Vec<Vec<u32>>,
    pub fps: u32,
    clip: Option<usize>,
    idx: usize,
    dir: i32,
    target: usize,
    goal: usize,
    then_out: bool,
    hold_ms: i64,
    hold_until: Option<i64>,
    running: bool,
}

impl Player {
    pub fn load(json: &str) -> Result<Self, serde_json::Error> {
        let m: Manifest = serde_json::from_str(json)?;
        let mut p = Player { fps: m.fps.max(1), hold_ms: 1500, ..Default::default() };
        for c in m.clips.values() {
            let (a, b) = (p.pose_id(&c.a), p.pose_id(&c.b));
            let step = if c.to >= c.from { 1 } else { -1 };
            let len = (c.to - c.from).unsigned_abs() as usize + 1;
            p.clips.push(Clip { dir: c.dir.clone(), from: c.from, step, len, a, b });
        }
        p.distances();
        let closed = p.pose_id("closed");
        p.jump_id(closed);
        Ok(p)
    }

    fn pose_id(&mut self, name: &str) -> usize {
        match self.poses.iter().position(|p| p == name) {
            Some(i) => i,
            None => {
                self.poses.push(name.to_owned());
                self.poses.len() - 1
            }
        }
    }

    fn find(&self, name: &str) -> Option<usize> {
        self.poses.iter().position(|p| p == name)
    }

    fn distances(&mut self) {
        let n = self.poses.len();
        let mut d = vec![vec![INF; n]; n];
        for (i, row) in d.iter_mut().enumerate() {
            row[i] = 0;
        }
        for c in &self.clips {
            let w = (c.len - 1) as u32;
            d[c.a][c.b] = d[c.a][c.b].min(w);
            d[c.b][c.a] = d[c.b][c.a].min(w);
        }
        for k in 0..n {
            for u in 0..n {
                for v in 0..n {
                    let via = d[u][k].saturating_add(d[k][v]);
                    if via < d[u][v] {
                        d[u][v] = via;
                    }
                }
            }
        }
        self.dist = d;
    }

    fn d(&self, u: usize, v: usize) -> u32 {
        self.dist.get(u).and_then(|r| r.get(v)).copied().unwrap_or(INF)
    }

    /// The pose we're exactly at, or None between poses.
    fn node(&self) -> Option<usize> {
        let c = &self.clips[self.clip?];
        if self.idx == 0 {
            Some(c.a)
        } else if self.idx == c.len - 1 {
            Some(c.b)
        } else {
            None
        }
    }

    pub fn pose(&self) -> Option<&str> {
        self.node().map(|i| self.poses[i].as_str())
    }

    pub fn goal(&self) -> &str {
        self.poses.get(self.goal).map_or("closed", String::as_str)
    }

    /// Path of the current frame under the frames folder, e.g. "case_open/0064.webp".
    pub fn frame(&self) -> Option<String> {
        let c = &self.clips[self.clip?];
        Some(format!("{}/{:04}.webp", c.dir, c.from + c.step * self.idx as i32))
    }

    /// True while frames are changing or a timed hold is pending: tick until false.
    pub fn busy(&self) -> bool {
        self.running || self.hold_until.is_some()
    }

    pub fn jump(&mut self, pose: &str) {
        if let Some(id) = self.find(pose) {
            self.jump_id(id);
        }
    }

    fn jump_id(&mut self, pose: usize) {
        self.running = false;
        self.hold_until = None;
        self.then_out = false;
        if let Some((i, c)) = self.clips.iter().enumerate().find(|(_, c)| c.a == pose || c.b == pose) {
            self.idx = if c.a == pose { 0 } else { c.len - 1 };
            self.clip = Some(i);
        }
        self.target = pose;
        self.goal = pose;
    }

    pub fn open_lid(&mut self, now_ms: i64) {
        self.jump("closed");
        self.go("in", "open", now_ms);
    }

    /// No per-bud information: open the lid, pause, then both buds out.
    pub fn play_full(&mut self, hold_ms: i64, now_ms: i64) {
        self.open_lid(now_ms);
        self.hold_ms = hold_ms;
        self.then_out = true;
        // If the lid clip is already done (it can't be, but keep it correct), start the hold.
        self.check_arrived(now_ms);
    }

    pub fn set_sides(&mut self, left_out: bool, right_out: bool, now_ms: i64) {
        self.set_sides_inner(left_out, right_out, false, now_ms)
    }

    fn set_sides_inner(&mut self, left_out: bool, right_out: bool, auto: bool, now_ms: i64) {
        if self.goal() == "closed" && !auto {
            return; // lid closing or closed
        }
        if !auto {
            self.hold_until = None;
            self.then_out = false;
        }
        let pose = match (left_out, right_out) {
            (true, true) => "both",
            (true, false) => "left",
            (false, true) => "right",
            (false, false) => "in",
        };
        self.go(pose, "open", now_ms);
    }

    /// Out-of-case poses already show a shut lid, so only "in" animates back to closed.
    pub fn play_to(&mut self, pose: &str, now_ms: i64) {
        self.hold_until = None;
        self.then_out = false;
        let current = self.poses.get(self.target).cloned().unwrap_or_default();
        if pose == "closed" && OUT_POSES.contains(&current.as_str()) {
            self.go(&current, "closed", now_ms);
        } else {
            self.go(pose, pose, now_ms);
        }
    }

    fn go(&mut self, pose: &str, goal: &str, now_ms: i64) {
        let (Some(t), Some(g)) = (self.find(pose), self.find(goal).or(self.find(pose))) else { return };
        // "open" isn't a pose; it's remembered as the target, so the goal is "not closed".
        self.target = t;
        self.goal = if goal == "open" { t } else { g };
        if !self.check_arrived(now_ms) {
            self.running = true;
        }
    }

    fn reachable(&self) -> bool {
        let Some(ci) = self.clip else { return false };
        let c = &self.clips[ci];
        self.d(c.a, self.target).min(self.d(c.b, self.target)) < INF
    }

    fn check_arrived(&mut self, now_ms: i64) -> bool {
        if self.clip.is_some() && self.node() != Some(self.target) && self.reachable() {
            return false;
        }
        self.running = false;
        if self.poses[self.target] == "in" && self.then_out {
            self.then_out = false;
            self.hold_until = Some(now_ms + self.hold_ms);
        }
        true
    }

    /// Advance one frame (call every 1000/fps ms while `busy()`). True if the frame changed.
    pub fn step(&mut self, now_ms: i64) -> bool {
        if let Some(t) = self.hold_until {
            if now_ms >= t {
                self.hold_until = None;
                self.set_sides_inner(true, true, true, now_ms);
            }
        }
        if !self.running {
            return false;
        }
        let Some(mut ci) = self.clip else {
            self.running = false;
            return false;
        };
        match self.node() {
            Some(here) if here != self.target => {
                // At a pose: take the first clip of the shortest route to the target.
                let mut best: Option<(u32, usize, usize)> = None;
                for (i, c) in self.clips.iter().enumerate() {
                    if here != c.a && here != c.b {
                        continue;
                    }
                    let other = if here == c.a { c.b } else { c.a };
                    let cost = ((c.len - 1) as u32).saturating_add(self.d(other, self.target));
                    if best.is_none_or(|b| cost < b.0) {
                        best = Some((cost, i, if here == c.a { 0 } else { c.len - 1 }));
                    }
                }
                if let Some((_, i, idx)) = best {
                    ci = i;
                    self.clip = Some(i);
                    self.idx = idx;
                }
                self.dir = if self.idx == 0 { 1 } else { -1 };
            }
            _ => {
                // Between poses: head for whichever end is closer (ties keep direction).
                let c = &self.clips[ci];
                let via_a = (self.idx as u32).saturating_add(self.d(c.a, self.target));
                let via_b = ((c.len - 1 - self.idx) as u32).saturating_add(self.d(c.b, self.target));
                if via_a != via_b {
                    self.dir = if via_a < via_b { -1 } else { 1 };
                }
            }
        }
        if self.dir == 0 {
            self.dir = 1; // never sit still while "running"
        }
        let last = self.clips[ci].len - 1;
        let before = self.idx;
        self.idx = (self.idx as i64 + i64::from(self.dir)).clamp(0, last as i64) as usize;
        self.check_arrived(now_ms);
        self.idx != before
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MANIFEST: &str = r#"{"fps":30,"clips":{
        "lid":{"dir":"case_open","from":90,"to":64,"a":"closed","b":"in"},
        "both":{"dir":"case_open","from":64,"to":1,"a":"in","b":"both"},
        "left":{"dir":"left_out","from":64,"to":1,"a":"in","b":"left"},
        "right":{"dir":"right_out","from":64,"to":1,"a":"in","b":"right"},
        "left_after_right":{"dir":"left_after_right","from":90,"to":1,"a":"right","b":"both"},
        "right_after_left":{"dir":"right_after_left","from":90,"to":1,"a":"left","b":"both"}}}"#;

    fn run(p: &mut Player, now: &mut i64) -> usize {
        let mut n = 0;
        while p.busy() && n < 10_000 {
            *now += 33;
            p.step(*now);
            n += 1;
        }
        n
    }

    #[test]
    fn opens_and_follows_buds() {
        let mut p = Player::load(MANIFEST).unwrap();
        let mut now = 0;
        assert_eq!(p.frame().as_deref(), Some("case_open/0090.webp"));
        p.open_lid(now);
        assert_eq!(run(&mut p, &mut now), 26);
        assert_eq!(p.pose(), Some("in"));
        assert_eq!(p.frame().as_deref(), Some("case_open/0064.webp"));
        p.set_sides(true, false, now);
        run(&mut p, &mut now);
        assert_eq!(p.pose(), Some("left"));
        // The right bud follows: direct clip left -> both.
        p.set_sides(true, true, now);
        assert_eq!(run(&mut p, &mut now), 89);
        assert_eq!(p.pose(), Some("both"));
        // Close: out poses show a shut lid, so it stays where it is.
        p.play_to("closed", now);
        assert!(!p.busy());
        assert_eq!((p.goal(), p.pose()), ("closed", Some("both")));
    }

    #[test]
    fn turns_around_mid_clip() {
        let mut p = Player::load(MANIFEST).unwrap();
        let mut now = 0;
        p.open_lid(now);
        run(&mut p, &mut now);
        p.set_sides(false, true, now);
        for _ in 0..10 {
            now += 33;
            p.step(now);
        }
        p.set_sides(false, false, now);
        assert!(run(&mut p, &mut now) <= 11);
        assert_eq!(p.pose(), Some("in"));
    }

    #[test]
    fn timed_full_sequence() {
        let mut p = Player::load(MANIFEST).unwrap();
        let mut now = 0;
        p.play_full(1500, now);
        run(&mut p, &mut now);
        assert_eq!(p.pose(), Some("both"));
        // Closed lid ignores side updates.
        let mut q = Player::load(MANIFEST).unwrap();
        q.set_sides(true, true, 0);
        assert!(!q.busy());
    }
}
