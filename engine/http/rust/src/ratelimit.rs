//! Engine-wide token bucket shared by every connection of every task.

use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

pub struct RateLimiter {
    bps: AtomicU64,
    state: Mutex<Bucket>,
}

struct Bucket {
    tokens: f64,
    last: Instant,
}

impl Default for RateLimiter {
    fn default() -> Self {
        Self::new()
    }
}

impl RateLimiter {
    pub fn new() -> Self {
        Self {
            bps: AtomicU64::new(0),
            state: Mutex::new(Bucket {
                tokens: 0.0,
                last: Instant::now(),
            }),
        }
    }

    /// 0 disables limiting. Applies to bytes requested after the call.
    pub fn set_rate(&self, bps: u64) {
        let mut b = self.state.lock().unwrap();
        b.tokens = 0.0;
        b.last = Instant::now();
        self.bps.store(bps, Ordering::Release);
    }

    pub fn rate(&self) -> u64 {
        self.bps.load(Ordering::Acquire)
    }

    /// Accounts for `n` bytes, sleeping long enough to keep the long-run rate at the limit.
    /// Callers consume first and wait afterwards, so a large chunk only delays the next one.
    pub async fn acquire(&self, n: usize) {
        let rate = self.bps.load(Ordering::Acquire);
        if rate == 0 || n == 0 {
            return;
        }
        let wait = {
            let mut b = self.state.lock().unwrap();
            let now = Instant::now();
            let burst = (rate as f64 * 0.25).max(64.0 * 1024.0);
            let elapsed = now.duration_since(b.last).as_secs_f64();
            b.last = now;
            b.tokens = (b.tokens + elapsed * rate as f64).min(burst);
            b.tokens -= n as f64;
            if b.tokens >= 0.0 {
                0.0
            } else {
                -b.tokens / rate as f64
            }
        };
        if wait > 0.0 {
            tokio::time::sleep(Duration::from_secs_f64(wait.min(10.0))).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn limits_throughput() {
        let rl = RateLimiter::new();
        rl.set_rate(1024 * 1024);
        let start = Instant::now();
        for _ in 0..32 {
            rl.acquire(64 * 1024).await;
        }
        let secs = start.elapsed().as_secs_f64();
        // 2 MiB at 1 MiB/s, minus the initial burst allowance.
        assert!(secs > 1.5, "took {secs}");
        assert!(secs < 3.0, "took {secs}");
    }
}
