//! Speed estimation and snapshot shaping.

use std::time::Instant;

use crate::NativeSegment;

pub const MAX_SNAPSHOT_SEGMENTS: usize = 64;

/// Exponentially weighted throughput over a ~3 s horizon, independent of how often it is sampled.
pub struct SpeedMeter {
    last_t: Instant,
    last_bytes: u64,
    ewma: f64,
    horizon: f64,
}

impl SpeedMeter {
    pub fn new(initial_bytes: u64) -> Self {
        Self {
            last_t: Instant::now(),
            last_bytes: initial_bytes,
            ewma: 0.0,
            horizon: 3.0,
        }
    }

    pub fn sample(&mut self, bytes: u64) -> u64 {
        let now = Instant::now();
        let dt = now.duration_since(self.last_t).as_secs_f64();
        if bytes < self.last_bytes {
            // Restarted from zero (non-resumable retry).
            self.last_bytes = bytes;
            self.last_t = now;
            self.ewma = 0.0;
            return 0;
        }
        if dt >= 0.2 {
            let inst = (bytes - self.last_bytes) as f64 / dt;
            let alpha = 1.0 - (-dt / self.horizon).exp();
            self.ewma += alpha * (inst - self.ewma);
            self.last_t = now;
            self.last_bytes = bytes;
        }
        self.ewma.max(0.0) as u64
    }
}

/// Per-connection rate used by work stealing; updated by the owning worker only.
pub struct RateMeter {
    window_start: Instant,
    window_bytes: u64,
    rate: f64,
}

impl Default for RateMeter {
    fn default() -> Self {
        Self::new()
    }
}

impl RateMeter {
    pub fn new() -> Self {
        Self {
            window_start: Instant::now(),
            window_bytes: 0,
            rate: 0.0,
        }
    }

    /// Returns the smoothed bytes/s after adding `n` bytes (0 until the first 250 ms window closes).
    pub fn add(&mut self, n: u64) -> u64 {
        self.window_bytes += n;
        let dt = self.window_start.elapsed().as_secs_f64();
        if dt >= 0.25 {
            let inst = self.window_bytes as f64 / dt;
            self.rate = if self.rate == 0.0 {
                inst
            } else {
                self.rate * 0.6 + inst * 0.4
            };
            self.window_bytes = 0;
            self.window_start = Instant::now();
        }
        self.rate as u64
    }
}

pub fn eta(total: i64, downloaded: u64, speed: u64) -> i64 {
    if total < 0 || speed == 0 {
        return -1;
    }
    let remaining = (total as u64).saturating_sub(downloaded);
    remaining.div_ceil(speed) as i64
}

/// Caps a segment list at [MAX_SNAPSHOT_SEGMENTS] by merging finished neighbours first, then any
/// neighbours. Input must be sorted by `start` and contiguous.
pub fn compact_segments(mut segs: Vec<NativeSegment>) -> Vec<NativeSegment> {
    if segs.len() <= MAX_SNAPSHOT_SEGMENTS {
        return segs;
    }
    let finished = |s: &NativeSegment| !s.active && s.downloaded > s.end - s.start;
    let mut merged: Vec<NativeSegment> = Vec::with_capacity(segs.len());
    for s in segs.drain(..) {
        if let Some(last) = merged.last_mut()
            && finished(last)
            && finished(&s)
        {
            last.end = s.end;
            last.downloaded += s.downloaded;
            continue;
        }
        merged.push(s);
    }
    while merged.len() > MAX_SNAPSHOT_SEGMENTS {
        let mut next = Vec::with_capacity(merged.len() / 2 + 1);
        let mut it = merged.into_iter();
        while let Some(mut a) = it.next() {
            if let Some(b) = it.next() {
                a.end = b.end;
                a.downloaded += b.downloaded;
                a.active |= b.active;
            }
            next.push(a);
        }
        merged = next;
    }
    merged
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compaction_caps_list() {
        let segs: Vec<NativeSegment> = (0..300)
            .map(|i| NativeSegment {
                start: i * 10,
                end: i * 10 + 9,
                downloaded: if i % 3 == 0 { 5 } else { 10 },
                active: i % 3 == 0,
            })
            .collect();
        let total: i64 = segs.iter().map(|s| s.downloaded).sum();
        let out = compact_segments(segs);
        assert!(out.len() <= MAX_SNAPSHOT_SEGMENTS);
        assert_eq!(out.iter().map(|s| s.downloaded).sum::<i64>(), total);
        assert_eq!(out.first().unwrap().start, 0);
        assert_eq!(out.last().unwrap().end, 2999);
    }
}
