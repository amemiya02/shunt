//! Backoff, jitter and a small dynamic concurrency limiter.

use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use tokio::sync::Notify;

/// Exponential backoff `base * 2^attempt` capped at `max`, with ±50 % jitter.
pub fn backoff(attempt: u32, base: Duration, max: Duration) -> Duration {
    let exp = base.saturating_mul(1u32 << attempt.min(16));
    let capped = exp.min(max);
    let jitter = 0.5 + unit_random();
    capped.mul_f64(jitter).min(max)
}

/// Uniform value in [0, 1) from a process-wide splitmix64 sequence; good enough for jitter.
pub fn unit_random() -> f64 {
    static STATE: AtomicU64 = AtomicU64::new(0);
    let mut s = STATE.load(Ordering::Relaxed);
    if s == 0 {
        s = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(1)
            | 1;
    }
    let next = s.wrapping_add(0x9E37_79B9_7F4A_7C15);
    STATE.store(next, Ordering::Relaxed);
    let mut z = next;
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^= z >> 31;
    (z >> 11) as f64 / (1u64 << 53) as f64
}

/// A concurrency limit that can be lowered and raised while permits are held.
pub struct DynLimiter {
    active: AtomicUsize,
    notify: Notify,
}

pub struct Permit<'a> {
    limiter: &'a DynLimiter,
}

impl Drop for Permit<'_> {
    fn drop(&mut self) {
        self.limiter.active.fetch_sub(1, Ordering::AcqRel);
        self.limiter.notify.notify_waiters();
    }
}

impl Default for DynLimiter {
    fn default() -> Self {
        Self::new()
    }
}

impl DynLimiter {
    pub fn new() -> Self {
        Self {
            active: AtomicUsize::new(0),
            notify: Notify::new(),
        }
    }

    pub fn active(&self) -> usize {
        self.active.load(Ordering::Acquire)
    }

    /// Waits until fewer than `cap()` permits are held. `cap` is re-evaluated on every wake-up and at
    /// least every 250 ms, so live changes to the limit take effect.
    pub async fn acquire(&self, cap: impl Fn() -> usize) -> Permit<'_> {
        loop {
            let notified = self.notify.notified();
            let current = self.active.load(Ordering::Acquire);
            if current < cap().max(1) {
                if self
                    .active
                    .compare_exchange(current, current + 1, Ordering::AcqRel, Ordering::Acquire)
                    .is_ok()
                {
                    return Permit { limiter: self };
                }
                continue;
            }
            let _ = tokio::time::timeout(Duration::from_millis(250), notified).await;
        }
    }

    pub fn wake(&self) {
        self.notify.notify_waiters();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backoff_is_bounded() {
        for attempt in 0..40 {
            let d = backoff(attempt, Duration::from_millis(100), Duration::from_secs(5));
            assert!(d <= Duration::from_secs(5));
            assert!(d >= Duration::from_millis(50));
        }
    }
}
