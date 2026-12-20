//! Segmented HTTP download with dynamic work stealing, adaptive concurrency and durable resume.
//!
//! Invariants:
//! * A segment is either owned by exactly one worker or unowned; an unowned segment has `pos == written`.
//! * `written` only advances after the positional write returned; checkpoints record `written` captured
//!   *before* `fdatasync`, so recorded progress never exceeds durable bytes.
//! * A steal shrinks the victim's `end` under the victim's lock; the victim never accepts bytes past it.

use std::fs::File;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use reqwest::{Response, StatusCode};
use tokio::sync::{mpsc, oneshot};
use tokio::task::JoinSet;

use crate::disk;
use crate::engine::{EngineShared, Outcome, Progress, StopReason, TaskControl, Telemetry};
use crate::error::{EngineError, NativeErrorCode};
use crate::net::{self, Failure, RequestCtx, Validators};
use crate::retry;
use crate::sidecar::{self, HttpState, OPEN_END, Sidecar};
use crate::telemetry::RateMeter;
use crate::{NativeEvent, NativeRefreshOutcome, NativeSegment, NativeTaskSpec};

const SAMPLE_LEN: u64 = 64 * 1024;
const MIN_KEEP: u64 = 256 * 1024;
const ALIGN: u64 = 4096;
/// A connection needs this long to produce a rate before it can be judged for stealing.
const MEASURE_GRACE_MS: u64 = 1000;
/// No bytes for this long counts as a stalled connection (rate 0).
const STALL_MS: u64 = 2000;

pub struct Seg {
    start: u64,
    range: Mutex<SegRange>,
    written: AtomicU64,
    rate: AtomicU64,
    owned_since_ms: AtomicU64,
    last_data_ms: AtomicU64,
    pos_m: AtomicU64,
    end_m: AtomicU64,
    owned_m: AtomicBool,
}

struct SegRange {
    pos: u64,
    end: u64,
    owned: bool,
}

impl Seg {
    fn new(start: u64, end: u64, written: u64, owned: bool) -> Arc<Self> {
        Arc::new(Self {
            start,
            range: Mutex::new(SegRange {
                pos: written,
                end,
                owned,
            }),
            written: AtomicU64::new(written),
            rate: AtomicU64::new(0),
            owned_since_ms: AtomicU64::new(0),
            last_data_ms: AtomicU64::new(0),
            pos_m: AtomicU64::new(written),
            end_m: AtomicU64::new(end),
            owned_m: AtomicBool::new(owned),
        })
    }

    fn sync_mirror(&self, r: &SegRange) {
        self.pos_m.store(r.pos, Ordering::Release);
        self.end_m.store(r.end, Ordering::Release);
        self.owned_m.store(r.owned, Ordering::Release);
    }

    fn bounds(&self) -> (u64, u64) {
        let r = self.range.lock().unwrap();
        (r.pos, r.end)
    }

    /// Accepts up to `n` received bytes; returns how many fit before `end` and whether `end` was reached.
    fn advance(&self, n: u64) -> (u64, bool) {
        let mut r = self.range.lock().unwrap();
        let avail = r.end.saturating_sub(r.pos);
        let take = n.min(avail);
        r.pos += take;
        self.sync_mirror(&r);
        (take, r.pos >= r.end)
    }

    /// The length became known at EOF.
    fn close_at_pos(&self) -> u64 {
        let mut r = self.range.lock().unwrap();
        r.end = r.pos;
        self.sync_mirror(&r);
        r.pos
    }

    fn set_end(&self, end: u64) {
        let mut r = self.range.lock().unwrap();
        r.end = end;
        self.sync_mirror(&r);
    }

    fn is_done(&self) -> bool {
        let end = self.end_m.load(Ordering::Acquire);
        end != OPEN_END
            && self.written.load(Ordering::Acquire) >= end
            && !self.owned_m.load(Ordering::Acquire)
    }
}

/// Counters exposed to tests and diagnostics.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TaskStats {
    pub steals: u32,
    pub min_cap: usize,
    pub peak_connections: usize,
    pub single_stream: bool,
    pub resumed_from: u64,
}

enum StartMode {
    Fresh,
    Resume,
    AlreadyComplete(u64),
}

enum SegEnd {
    Finished,
    Retire,
    Stopped,
}

pub struct HttpTask {
    shared: Arc<EngineShared>,
    id: String,
    spec_total: i64,
    max_cap: usize,
    pub control: Arc<TaskControl>,
    request: Arc<RwLock<RequestCtx>>,
    part: PathBuf,
    sidecar: PathBuf,
    output: PathBuf,
    file: Arc<File>,
    mode: Mutex<Option<StartMode>>,
    total: AtomicI64,
    validators: Mutex<Validators>,
    single: AtomicBool,
    table: Mutex<Vec<Arc<Seg>>>,
    downloaded: AtomicU64,
    connections: AtomicUsize,
    workers: AtomicUsize,
    cap: AtomicUsize,
    last_throttle: Mutex<Instant>,
    epoch: Instant,
    last_progress_ms: AtomicU64,
    /// Smoothed rate of connections that finished their segment; the thief's expected speed.
    conn_rate: AtomicU64,
    failures: AtomicU32,
    flush_epoch: AtomicU64,
    steals: AtomicU32,
    min_cap: AtomicUsize,
    peak_connections: AtomicUsize,
    resumed_from: u64,
}

pub async fn launch(shared: &Arc<EngineShared>, spec: NativeTaskSpec) {
    match HttpTask::load(shared, &spec).await {
        Ok((task, flush_rx)) => {
            let initial = task.downloaded.load(Ordering::Relaxed);
            let run = task.clone().run(flush_rx);
            shared.launch(
                spec.task_id.clone(),
                task.control.clone(),
                task.clone(),
                task.request.clone(),
                initial,
                run,
            );
        }
        Err(e) => shared.fail_before_launch(&spec.task_id, e),
    }
}

impl HttpTask {
    async fn load(
        shared: &Arc<EngineShared>,
        spec: &NativeTaskSpec,
    ) -> Result<(Arc<Self>, mpsc::UnboundedReceiver<oneshot::Sender<()>>), EngineError> {
        let request = RequestCtx::from_native(&spec.request)?;
        let part = disk::part_path(&spec.output_path);
        let sidecar_path = disk::sidecar_path(&spec.state_dir, &spec.task_id);
        let output = PathBuf::from(&spec.output_path);
        let (p, s, o) = (part.clone(), sidecar_path.clone(), output.clone());
        let expected = spec.total_bytes;
        let (file, state, mode) =
            tokio::task::spawn_blocking(move || load_files(&p, &s, &o, expected))
                .await
                .map_err(|e| EngineError::unknown(format!("load failed: {e}")))??;

        let max_cap = (spec.connections.max(1) as usize).min(shared.tuning.max_connections);
        let (control, flush_rx) = TaskControl::new();
        let mut segs = Vec::new();
        let mut total = spec.total_bytes;
        let mut validators = Validators {
            etag: spec.etag.clone(),
            last_modified: spec.last_modified.clone(),
        };
        let mut downloaded = 0;
        if let (StartMode::Resume, Some(st)) = (&mode, &state) {
            total = st.total;
            validators = st.validators.clone();
            for s in &st.segments {
                segs.push(Seg::new(s[0], s[1], s[2], false));
            }
            downloaded = st.durable_bytes();
        }
        if let StartMode::AlreadyComplete(len) = mode {
            total = len as i64;
            downloaded = len;
        }
        let now = Instant::now();
        let task = Arc::new(Self {
            shared: shared.clone(),
            id: spec.task_id.clone(),
            spec_total: spec.total_bytes,
            max_cap,
            control,
            request: Arc::new(RwLock::new(request)),
            part,
            sidecar: sidecar_path,
            output,
            file: Arc::new(file),
            mode: Mutex::new(Some(mode)),
            total: AtomicI64::new(total),
            validators: Mutex::new(validators),
            single: AtomicBool::new(false),
            table: Mutex::new(segs),
            downloaded: AtomicU64::new(downloaded),
            connections: AtomicUsize::new(0),
            workers: AtomicUsize::new(0),
            cap: AtomicUsize::new(max_cap),
            last_throttle: Mutex::new(now),
            epoch: now,
            last_progress_ms: AtomicU64::new(0),
            conn_rate: AtomicU64::new(0),
            failures: AtomicU32::new(0),
            flush_epoch: AtomicU64::new(0),
            steals: AtomicU32::new(0),
            min_cap: AtomicUsize::new(max_cap),
            peak_connections: AtomicUsize::new(0),
            resumed_from: downloaded,
        });
        Ok((task, flush_rx))
    }

    async fn run(
        self: Arc<Self>,
        mut flush_rx: mpsc::UnboundedReceiver<oneshot::Sender<()>>,
    ) -> Outcome {
        let outcome = self.run_inner(&mut flush_rx).await;
        self.shared.record_stats(&self.id, self.stats());
        outcome
    }

    fn stats(&self) -> TaskStats {
        TaskStats {
            steals: self.steals.load(Ordering::Relaxed),
            min_cap: self.min_cap.load(Ordering::Relaxed),
            peak_connections: self.peak_connections.load(Ordering::Relaxed),
            single_stream: self.single.load(Ordering::Relaxed),
            resumed_from: self.resumed_from,
        }
    }

    async fn run_inner(
        self: &Arc<Self>,
        flush_rx: &mut mpsc::UnboundedReceiver<oneshot::Sender<()>>,
    ) -> Outcome {
        let mode = self
            .mode
            .lock()
            .unwrap()
            .take()
            .unwrap_or(StartMode::Resume);
        let mut workers: JoinSet<()> = JoinSet::new();
        match mode {
            StartMode::AlreadyComplete(len) => return self.complete_existing(len).await,
            StartMode::Fresh => match self.first_connection().await {
                Ok(Some((seg, resp))) => {
                    self.workers.fetch_add(1, Ordering::AcqRel);
                    workers.spawn(self.clone().worker(Some((seg, Some(resp)))));
                }
                Ok(None) => {}
                Err(outcome) => return outcome,
            },
            StartMode::Resume => {}
        }

        let mut checkpoint = tokio::time::interval(self.checkpoint_interval());
        checkpoint.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        checkpoint.tick().await;
        let mut tick = tokio::time::interval(Duration::from_millis(500));
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

        loop {
            let stopping = self.control.is_stopping();
            if !stopping {
                self.fill_workers(&mut workers);
            }
            if workers.is_empty() && (stopping || self.is_complete() || !self.has_claimable()) {
                break;
            }
            tokio::select! {
                _ = self.control.cancel.cancelled(), if !stopping => {}
                Some(_) = workers.join_next() => {}
                Some(ack) = flush_rx.recv() => {
                    self.flush_epoch.fetch_add(1, Ordering::AcqRel);
                    tokio::time::sleep(Duration::from_millis(150)).await;
                    if let Err(e) = self.checkpoint(false).await {
                        self.control.stop(StopReason::Fatal(e));
                    }
                    let _ = ack.send(());
                }
                _ = checkpoint.tick() => {
                    if let Err(e) = self.checkpoint(false).await {
                        self.control.stop(StopReason::Fatal(e));
                    }
                    checkpoint.reset_after(self.checkpoint_interval());
                }
                _ = tick.tick() => self.maybe_recover(),
            }
        }

        let reason = self.control.reason();
        if reason.is_none() && self.is_complete() {
            return self.finalize().await;
        }
        if reason != Some(StopReason::Removed)
            && let Err(e) = self.checkpoint(false).await
            && reason.is_none()
        {
            return Outcome::Failed(e);
        }
        match reason {
            None => Outcome::Failed(EngineError::unknown("transfer stopped without completing")),
            r => Outcome::from_stop(r),
        }
    }

    fn now_ms(&self) -> u64 {
        self.epoch.elapsed().as_millis() as u64
    }

    fn mark_owned(&self, seg: &Seg) {
        let now = self.now_ms();
        seg.owned_since_ms.store(now, Ordering::Release);
        seg.last_data_ms.store(now, Ordering::Release);
    }

    /// Measured rate, 0 when the connection stalled; None while it is too young to judge.
    fn judged_rate(&self, seg: &Seg, now: u64) -> Option<u64> {
        let since = seg.owned_since_ms.load(Ordering::Acquire);
        let last = seg.last_data_ms.load(Ordering::Acquire).max(since);
        if now.saturating_sub(last) > STALL_MS {
            return Some(0);
        }
        match seg.rate.load(Ordering::Acquire) {
            0 if now.saturating_sub(since) < MEASURE_GRACE_MS => None,
            r => Some(r),
        }
    }

    fn checkpoint_interval(&self) -> Duration {
        let base = self.shared.tuning.checkpoint_interval;
        if self.shared.thermal() {
            base * 2
        } else {
            base
        }
    }

    fn effective_cap(&self) -> usize {
        if self.single.load(Ordering::Acquire) {
            return 1;
        }
        let cap = self.cap.load(Ordering::Acquire).max(1);
        if self.shared.thermal() {
            (cap / 2).max(1)
        } else {
            cap
        }
    }

    fn fill_workers(self: &Arc<Self>, set: &mut JoinSet<()>) {
        while self.workers.load(Ordering::Acquire) < self.effective_cap() {
            match self.claim() {
                Some(seg) => {
                    self.workers.fetch_add(1, Ordering::AcqRel);
                    set.spawn(self.clone().worker(Some((seg, None))));
                }
                None => break,
            }
        }
    }

    /// A worker above the cap leaves; the CAS guarantees exactly the excess number of workers retire.
    fn try_retire(&self) -> bool {
        loop {
            let w = self.workers.load(Ordering::Acquire);
            if w <= self.effective_cap() {
                return false;
            }
            if self
                .workers
                .compare_exchange(w, w - 1, Ordering::AcqRel, Ordering::Acquire)
                .is_ok()
            {
                return true;
            }
        }
    }

    fn is_complete(&self) -> bool {
        let table = self.table.lock().unwrap();
        self.total.load(Ordering::Acquire) >= 0 && table.iter().all(|s| s.is_done())
    }

    fn has_claimable(&self) -> bool {
        let table = self.table.lock().unwrap();
        table.iter().any(|s| {
            let r = s.range.lock().unwrap();
            !r.owned && r.pos < r.end
        })
    }

    /// Next work item: an unowned unfinished segment, else the tail of the slowest-to-finish segment.
    fn claim(&self) -> Option<Arc<Seg>> {
        let mut table = self.table.lock().unwrap();
        for seg in table.iter() {
            let mut r = seg.range.lock().unwrap();
            if !r.owned && r.pos < r.end {
                r.owned = true;
                seg.sync_mirror(&r);
                self.mark_owned(seg);
                return Some(seg.clone());
            }
        }
        if self.single.load(Ordering::Acquire) || self.total.load(Ordering::Acquire) < 0 {
            return None;
        }
        let tuning = &self.shared.tuning;
        let (idx, victim) = table
            .iter()
            .enumerate()
            .filter(|(_, s)| {
                s.owned_m.load(Ordering::Acquire) && s.end_m.load(Ordering::Acquire) != OPEN_END
            })
            .max_by_key(|(_, s)| {
                s.end_m
                    .load(Ordering::Acquire)
                    .saturating_sub(s.pos_m.load(Ordering::Acquire))
            })
            .map(|(i, s)| (i, s.clone()))?;
        let now = self.now_ms();
        let rate_v = self.judged_rate(&victim, now)? as f64;
        let mut peers: Vec<u64> = table
            .iter()
            .filter(|s| !Arc::ptr_eq(s, &victim) && s.owned_m.load(Ordering::Acquire))
            .filter_map(|s| self.judged_rate(s, now))
            .filter(|&r| r > 0)
            .collect();
        let finished = self.conn_rate.load(Ordering::Acquire);
        if finished > 0 {
            peers.push(finished);
        }
        let mut r = victim.range.lock().unwrap();
        if !r.owned || r.end == OPEN_END {
            return None;
        }
        let remaining = r.end.saturating_sub(r.pos);
        if remaining < tuning.steal_min_bytes.max(2 * MIN_KEEP) {
            return None;
        }
        if rate_v > 0.0 && (remaining as f64 / rate_v) < tuning.steal_min_secs {
            return None;
        }
        let rate_t = if peers.is_empty() {
            rate_v
        } else {
            peers.iter().sum::<u64>() as f64 / peers.len() as f64
        };
        let keep_frac = if rate_v > 0.0 && rate_t > 0.0 {
            (rate_v / (rate_v + rate_t)).clamp(0.1, 0.5)
        } else {
            0.5
        };
        let keep = ((remaining as f64 * keep_frac) as u64).max(MIN_KEEP);
        let split = (r.pos + keep).div_ceil(ALIGN) * ALIGN;
        if split + MIN_KEEP > r.end {
            return None;
        }
        let old_end = r.end;
        r.end = split;
        victim.sync_mirror(&r);
        drop(r);
        let thief = Seg::new(split, old_end, split, true);
        self.mark_owned(&thief);
        table.insert(idx + 1, thief.clone());
        self.steals.fetch_add(1, Ordering::Relaxed);
        Some(thief)
    }

    fn release(&self, seg: &Seg) {
        let mut r = seg.range.lock().unwrap();
        r.owned = false;
        let written = seg.written.load(Ordering::Acquire);
        if r.pos > written {
            self.downloaded.fetch_sub(r.pos - written, Ordering::AcqRel);
            r.pos = written;
        }
        seg.sync_mirror(&r);
        seg.rate.store(0, Ordering::Release);
    }

    async fn worker(self: Arc<Self>, mut assignment: Option<(Arc<Seg>, Option<Response>)>) {
        let mut retired = false;
        loop {
            if self.control.is_stopping() {
                break;
            }
            let (seg, resp) = match assignment.take() {
                Some(a) => a,
                None => {
                    if self.try_retire() {
                        retired = true;
                        break;
                    }
                    match self.claim() {
                        Some(seg) => (seg, None),
                        None => break,
                    }
                }
            };
            let result = self.download(&seg, resp).await;
            let last_rate = seg.rate.load(Ordering::Acquire);
            self.release(&seg);
            let failure = match result {
                Ok(SegEnd::Finished) => {
                    if last_rate > 0 {
                        let _ = self.conn_rate.fetch_update(
                            Ordering::AcqRel,
                            Ordering::Acquire,
                            |old| {
                                Some(if old == 0 {
                                    last_rate
                                } else {
                                    (old * 3 + last_rate) / 4
                                })
                            },
                        );
                    }
                    continue;
                }
                Ok(SegEnd::Retire) => {
                    retired = true;
                    break;
                }
                Ok(SegEnd::Stopped) => break,
                Err(f) => f,
            };
            if self.single.load(Ordering::Acquire) {
                self.reset_single();
            }
            let wait = match failure {
                Failure::Expired(status) => {
                    self.control.stop(StopReason::NeedsRefresh(status));
                    break;
                }
                Failure::Fatal(e) => {
                    self.control.stop(StopReason::Fatal(e));
                    break;
                }
                Failure::Throttled {
                    status,
                    retry_after,
                } => {
                    self.on_throttle();
                    let n = self.failures.fetch_add(1, Ordering::AcqRel) + 1;
                    if self.should_give_up(n) {
                        let what = status
                            .map(|s| format!("HTTP {s}"))
                            .unwrap_or_else(|| "connection refused".into());
                        self.control
                            .stop(StopReason::Fatal(EngineError::network(format!(
                                "server keeps refusing: {what}"
                            ))));
                        break;
                    }
                    if self.try_retire() {
                        retired = true;
                        break;
                    }
                    retry_after.unwrap_or_else(|| self.backoff(n))
                }
                Failure::Transient(msg) => {
                    let n = self.failures.fetch_add(1, Ordering::AcqRel) + 1;
                    if self.should_give_up(n) {
                        self.control
                            .stop(StopReason::Fatal(EngineError::network(msg)));
                        break;
                    }
                    self.backoff(n)
                }
            };
            tokio::select! {
                _ = self.control.cancel.cancelled() => break,
                _ = tokio::time::sleep(wait) => {}
            }
        }
        if !retired {
            self.workers.fetch_sub(1, Ordering::AcqRel);
        }
    }

    fn backoff(&self, attempt: u32) -> Duration {
        let t = &self.shared.tuning;
        retry::backoff(attempt.saturating_sub(1), t.backoff_base, t.backoff_max)
    }

    fn should_give_up(&self, failures: u32) -> bool {
        let idle = self
            .now_ms()
            .saturating_sub(self.last_progress_ms.load(Ordering::Acquire));
        failures >= self.shared.tuning.min_failures
            && idle >= self.shared.tuning.stall_timeout.as_millis() as u64
    }

    /// Multiplicative-ish decrease: never above the number of connections that are still being served.
    fn on_throttle(&self) {
        let live = self.connections.load(Ordering::Acquire).max(1);
        let _ = self
            .cap
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |c| {
                Some(c.saturating_sub(1).min(live).max(1))
            });
        let cap = self.cap.load(Ordering::Acquire);
        self.min_cap.fetch_min(cap, Ordering::Relaxed);
        *self.last_throttle.lock().unwrap() = Instant::now();
    }

    /// Additive increase after a quiet period.
    fn maybe_recover(&self) {
        let mut last = self.last_throttle.lock().unwrap();
        if self.cap.load(Ordering::Acquire) < self.max_cap
            && last.elapsed() >= self.shared.tuning.recover_after
        {
            self.cap.fetch_add(1, Ordering::AcqRel);
            *last = Instant::now();
        }
    }

    fn reset_single(&self) {
        let table = self.table.lock().unwrap();
        if let Some(seg) = table.first() {
            let mut r = seg.range.lock().unwrap();
            r.pos = 0;
            seg.written.store(0, Ordering::Release);
            seg.sync_mirror(&r);
        }
        self.downloaded.store(0, Ordering::Release);
    }

    async fn first_connection(self: &Arc<Self>) -> Result<Option<(Arc<Seg>, Response)>, Outcome> {
        let mut attempt = 0u32;
        loop {
            if self.control.is_stopping() {
                return Ok(None);
            }
            let client = self.shared.client().map_err(Outcome::Failed)?;
            let req = self.request.read().unwrap().clone();
            let send = net::get(&client, &req, Some((0, None)), None).send();
            let resp = tokio::select! {
                _ = self.control.cancel.cancelled() => return Ok(None),
                r = send => r,
            };
            let failure = match resp {
                Ok(r)
                    if r.status() == StatusCode::OK
                        || r.status() == StatusCode::PARTIAL_CONTENT =>
                {
                    return self.setup_from_first(r).await.map(Some);
                }
                Ok(r)
                    if r.status() == StatusCode::RANGE_NOT_SATISFIABLE
                        && net::content_range(r.headers()).and_then(|c| c.total) == Some(0) =>
                {
                    return Err(self.complete_empty().await);
                }
                Ok(r) => net::classify_status(&r),
                Err(e) => net::classify_error(&e),
            };
            match failure {
                Failure::Expired(s) => return Err(Outcome::NeedsRefresh(s)),
                Failure::Fatal(e) => return Err(Outcome::Failed(e)),
                Failure::Throttled { retry_after, .. } => {
                    attempt += 1;
                    if self.should_give_up(attempt) {
                        return Err(Outcome::Failed(EngineError::network(
                            "server keeps refusing the connection",
                        )));
                    }
                    let wait = retry_after.unwrap_or_else(|| self.backoff(attempt));
                    tokio::select! {
                        _ = self.control.cancel.cancelled() => return Ok(None),
                        _ = tokio::time::sleep(wait) => {}
                    }
                }
                Failure::Transient(msg) => {
                    attempt += 1;
                    if self.should_give_up(attempt) {
                        return Err(Outcome::Failed(EngineError::network(msg)));
                    }
                    tokio::select! {
                        _ = self.control.cancel.cancelled() => return Ok(None),
                        _ = tokio::time::sleep(self.backoff(attempt)) => {}
                    }
                }
            }
        }
    }

    /// Turns the first response into the segment table. Its body becomes segment 0's stream.
    async fn setup_from_first(
        self: &Arc<Self>,
        resp: Response,
    ) -> Result<(Arc<Seg>, Response), Outcome> {
        let headers = resp.headers();
        let validators = Validators::from_headers(headers);
        let (total, single) = if resp.status() == StatusCode::PARTIAL_CONTENT {
            match net::content_range(headers) {
                Some(cr) if cr.start == Some(0) => {
                    (cr.total.map(|t| t as i64).unwrap_or(-1), false)
                }
                _ => {
                    return Err(Outcome::Failed(EngineError::new(
                        NativeErrorCode::HttpStatus,
                        "server sent a malformed Content-Range",
                    )));
                }
            }
        } else {
            (
                net::content_length(headers).map(|l| l as i64).unwrap_or(-1),
                true,
            )
        };
        *self.validators.lock().unwrap() = validators;
        self.single.store(single, Ordering::Release);
        self.total.store(total, Ordering::Release);
        if total == 0 {
            return Err(self.complete_empty().await);
        }
        let seg0 = {
            let mut table = self.table.lock().unwrap();
            table.clear();
            if total < 0 || single {
                let end = if total < 0 { OPEN_END } else { total as u64 };
                table.push(Seg::new(0, end, 0, true));
            } else {
                let bounds =
                    initial_bounds(total as u64, self.max_cap, self.shared.tuning.min_segment);
                for (i, w) in bounds.windows(2).enumerate() {
                    table.push(Seg::new(w[0], w[1], w[0], i == 0));
                }
            }
            table[0].clone()
        };
        self.mark_owned(&seg0);
        if total >= 0 && total != self.spec_total {
            self.shared.emit(NativeEvent::MetadataChanged {
                task_id: self.id.clone(),
                total_bytes: total,
                file_name: None,
            });
        }
        if total > 0 {
            let file = self.file.clone();
            let len = total as u64;
            let r = tokio::task::spawn_blocking(move || disk::preallocate(&file, len)).await;
            match r {
                Ok(Ok(())) => {}
                Ok(Err(e)) => return Err(Outcome::Failed(e)),
                Err(e) => return Err(Outcome::Failed(EngineError::unknown(e.to_string()))),
            }
        }
        if !single && let Err(e) = self.checkpoint(false).await {
            return Err(Outcome::Failed(e));
        }
        Ok((seg0, resp))
    }

    /// Opens a ranged connection for `seg` and validates that it continues the same resource.
    async fn open(&self, seg: &Seg) -> Result<Option<Response>, Failure> {
        let client = self.shared.client().map_err(Failure::Fatal)?;
        let req = self.request.read().unwrap().clone();
        let single = self.single.load(Ordering::Acquire);
        let (pos, end) = seg.bounds();
        let validators = self.validators.lock().unwrap().clone();
        let builder = if single {
            net::get(&client, &req, Some((0, None)), None)
        } else {
            let last = (end != OPEN_END).then(|| end - 1);
            net::get(&client, &req, Some((pos, last)), validators.if_range())
        };
        let resp = tokio::select! {
            _ = self.control.cancel.cancelled() => return Ok(None),
            r = builder.send() => r.map_err(|e| net::classify_error(&e))?,
        };
        let status = resp.status();
        let total = self.total.load(Ordering::Acquire);
        if single {
            let ok = status == StatusCode::OK
                || (status == StatusCode::PARTIAL_CONTENT
                    && net::content_range(resp.headers()).and_then(|c| c.start) == Some(0));
            if !ok {
                return Err(net::classify_status(&resp));
            }
            return Ok(Some(resp));
        }
        if status == StatusCode::OK {
            return Err(Failure::Fatal(EngineError::file_changed(
                "server answered a ranged request with the whole file; the file changed",
            )));
        }
        if status != StatusCode::PARTIAL_CONTENT {
            return Err(net::classify_status(&resp));
        }
        let cr = net::content_range(resp.headers()).ok_or_else(|| {
            Failure::Fatal(EngineError::new(
                NativeErrorCode::HttpStatus,
                "206 response without Content-Range",
            ))
        })?;
        if cr.start != Some(pos) {
            return Err(Failure::Fatal(EngineError::new(
                NativeErrorCode::HttpStatus,
                format!(
                    "server returned range starting at {:?}, expected {pos}",
                    cr.start
                ),
            )));
        }
        if let Some(t) = cr.total {
            if total >= 0 && t as i64 != total {
                return Err(Failure::Fatal(EngineError::file_changed(format!(
                    "size changed from {total} to {t}"
                ))));
            }
            if total < 0 && end == OPEN_END {
                self.total.store(t as i64, Ordering::Release);
                seg.set_end(t);
                self.shared.emit(NativeEvent::MetadataChanged {
                    task_id: self.id.clone(),
                    total_bytes: t as i64,
                    file_name: None,
                });
            }
        }
        if let Some(reason) = validators.conflict_with(&Validators::from_headers(resp.headers())) {
            return Err(Failure::Fatal(EngineError::file_changed(reason)));
        }
        Ok(Some(resp))
    }

    async fn download(&self, seg: &Arc<Seg>, resp: Option<Response>) -> Result<SegEnd, Failure> {
        let _conn = ConnGuard::new(self);
        let mut resp = match resp {
            Some(r) => r,
            None => match self.open(seg).await? {
                Some(r) => r,
                None => return Ok(SegEnd::Stopped),
            },
        };
        let mut writer = SegWriter::new(
            self.file.clone(),
            seg.clone(),
            self.shared.tuning.write_batch,
        );
        let mut meter = RateMeter::new();
        let began = Instant::now();
        let mut received = 0u64;
        let mut epoch = self.flush_epoch.load(Ordering::Acquire);
        let result = loop {
            let chunk = tokio::select! {
                biased;
                _ = self.control.cancel.cancelled() => break Ok(SegEnd::Stopped),
                c = resp.chunk() => c,
            };
            match chunk {
                Ok(Some(bytes)) => {
                    let (take, reached_end) = seg.advance(bytes.len() as u64);
                    if take > 0 {
                        received += take;
                        self.downloaded.fetch_add(take, Ordering::AcqRel);
                        let now = self.now_ms();
                        self.last_progress_ms.store(now, Ordering::Release);
                        seg.last_data_ms.store(now, Ordering::Release);
                        if self.failures.load(Ordering::Relaxed) != 0 {
                            self.failures.store(0, Ordering::Relaxed);
                        }
                        seg.rate.store(meter.add(take), Ordering::Release);
                        if let Err(e) = writer.push(&bytes[..take as usize]).await {
                            break Err(Failure::Fatal(e));
                        }
                        tokio::select! {
                            biased;
                            _ = self.control.cancel.cancelled() => break Ok(SegEnd::Stopped),
                            _ = self.shared.limiter.acquire(take as usize) => {}
                        }
                    }
                    if reached_end {
                        break Ok(SegEnd::Finished);
                    }
                    let e = self.flush_epoch.load(Ordering::Acquire);
                    if e != epoch {
                        epoch = e;
                        if let Err(e) = writer.flush().await {
                            break Err(Failure::Fatal(e));
                        }
                    }
                    if self.try_retire() {
                        break Ok(SegEnd::Retire);
                    }
                }
                Ok(None) => {
                    let (pos, end) = seg.bounds();
                    if end == OPEN_END {
                        let len = seg.close_at_pos();
                        self.total.store(len as i64, Ordering::Release);
                        break Ok(SegEnd::Finished);
                    }
                    if pos >= end {
                        break Ok(SegEnd::Finished);
                    }
                    break Err(Failure::Transient(format!(
                        "connection closed at byte {pos} of segment ending at {end}"
                    )));
                }
                Err(e) => break Err(net::classify_error(&e)),
            }
        };
        drop(resp);
        if matches!(result, Ok(SegEnd::Finished)) && received > 0 {
            // Short segments may finish before the windowed meter reports; their average is what a
            // future thief connection can expect.
            let secs = began.elapsed().as_secs_f64().max(0.01);
            seg.rate
                .store((received as f64 / secs) as u64, Ordering::Release);
        }
        match writer.flush().await {
            Ok(()) => result,
            Err(e) => Err(Failure::Fatal(e)),
        }
    }

    fn capture_state(&self, complete: bool) -> HttpState {
        let table = self.table.lock().unwrap();
        let mut segments: Vec<[u64; 3]> = Vec::with_capacity(table.len());
        for seg in table.iter() {
            let end = seg.end_m.load(Ordering::Acquire);
            let written = seg.written.load(Ordering::Acquire);
            if let Some(last) = segments.last_mut()
                && last[2] == last[1]
                && last[1] == seg.start
            {
                last[1] = end;
                last[2] = written;
                continue;
            }
            segments.push([seg.start, end, written]);
        }
        HttpState {
            version: sidecar::VERSION,
            total: self.total.load(Ordering::Acquire),
            resumable: !self.single.load(Ordering::Acquire),
            validators: self.validators.lock().unwrap().clone(),
            segments,
            complete,
        }
    }

    /// fdatasync the data, then atomically replace the control file.
    async fn checkpoint(&self, complete: bool) -> Result<(), EngineError> {
        if self.single.load(Ordering::Acquire) || self.table.lock().unwrap().is_empty() {
            return Ok(());
        }
        let state = self.capture_state(complete);
        let file = self.file.clone();
        let path = self.sidecar.clone();
        tokio::task::spawn_blocking(move || {
            disk::sync_data(&file)?;
            sidecar::store(&path, &Sidecar::Http(state))
        })
        .await
        .map_err(|e| EngineError::unknown(format!("checkpoint failed: {e}")))?
    }

    async fn finalize(&self) -> Outcome {
        let total = self.total.load(Ordering::Acquire).max(0) as u64;
        let single = self.single.load(Ordering::Acquire);
        let state = (!single).then(|| self.capture_state(true));
        let file = self.file.clone();
        let (part, output, sidecar_path) =
            (self.part.clone(), self.output.clone(), self.sidecar.clone());
        let result = tokio::task::spawn_blocking(move || -> Result<String, EngineError> {
            let len = file
                .metadata()
                .map_err(|e| EngineError::io("stat failed", &e))?
                .len();
            if len != total {
                file.set_len(total)
                    .map_err(|e| EngineError::io("cannot set file length", &e))?;
            }
            disk::sync_data(&file)?;
            if let Some(state) = state {
                sidecar::store(&sidecar_path, &Sidecar::Http(state))?;
            }
            finish_file(&part, &output, &sidecar_path)
        })
        .await;
        match result {
            Ok(Ok(sha)) => Outcome::Completed {
                artifacts: vec![self.output.to_string_lossy().into_owned()],
                total,
                sha256: Some(sha),
                container: "file".into(),
            },
            Ok(Err(e)) => Outcome::Failed(e),
            Err(e) => Outcome::Failed(EngineError::unknown(format!("finalize failed: {e}"))),
        }
    }

    async fn complete_empty(&self) -> Outcome {
        self.total.store(0, Ordering::Release);
        self.table.lock().unwrap().clear();
        if self.spec_total != 0 {
            self.shared.emit(NativeEvent::MetadataChanged {
                task_id: self.id.clone(),
                total_bytes: 0,
                file_name: None,
            });
        }
        self.finalize().await
    }

    /// The previous run renamed the file but died before reporting; just report it.
    async fn complete_existing(&self, len: u64) -> Outcome {
        let (output, sidecar_path) = (self.output.clone(), self.sidecar.clone());
        let result = tokio::task::spawn_blocking(move || -> Result<String, EngineError> {
            let sha = disk::sha256_file(&output)?;
            disk::remove_if_exists(&sidecar_path)?;
            Ok(sha)
        })
        .await;
        match result {
            Ok(Ok(sha)) => Outcome::Completed {
                artifacts: vec![self.output.to_string_lossy().into_owned()],
                total: len,
                sha256: Some(sha),
                container: "file".into(),
            },
            Ok(Err(e)) => Outcome::Failed(e),
            Err(e) => Outcome::Failed(EngineError::unknown(e.to_string())),
        }
    }
}

impl Telemetry for HttpTask {
    fn progress(&self) -> Progress {
        let total = self.total.load(Ordering::Acquire);
        let segments = if total > 0 {
            let table = self.table.lock().unwrap();
            table
                .iter()
                .map(|s| {
                    let end = s.end_m.load(Ordering::Acquire).min(total as u64);
                    let pos = s.pos_m.load(Ordering::Acquire);
                    NativeSegment {
                        start: s.start as i64,
                        end: end as i64 - 1,
                        downloaded: pos.saturating_sub(s.start) as i64,
                        active: s.owned_m.load(Ordering::Acquire),
                    }
                })
                .collect()
        } else {
            Vec::new()
        };
        Progress {
            downloaded: self.downloaded.load(Ordering::Acquire),
            total,
            connections: self.connections.load(Ordering::Acquire),
            segments,
            pieces: None,
        }
    }
}

struct ConnGuard<'a> {
    task: &'a HttpTask,
}

impl<'a> ConnGuard<'a> {
    fn new(task: &'a HttpTask) -> Self {
        let n = task.connections.fetch_add(1, Ordering::AcqRel) + 1;
        task.peak_connections.fetch_max(n, Ordering::Relaxed);
        Self { task }
    }
}

impl Drop for ConnGuard<'_> {
    fn drop(&mut self) {
        self.task.connections.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Batches received bytes and writes them positionally on the blocking pool, double-buffered so the
/// socket keeps being read while the previous batch is written.
struct SegWriter {
    file: Arc<File>,
    seg: Arc<Seg>,
    batch: usize,
    buf: Vec<u8>,
    spare: Option<Vec<u8>>,
    offset: u64,
    pending: Option<PendingWrite>,
}

/// A write running on the blocking pool (returns its buffer for reuse) and the bytes it covers.
type PendingWrite = (tokio::task::JoinHandle<Result<Vec<u8>, EngineError>>, u64);

impl SegWriter {
    fn new(file: Arc<File>, seg: Arc<Seg>, batch: usize) -> Self {
        let offset = seg.written.load(Ordering::Acquire);
        Self {
            file,
            seg,
            batch,
            buf: Vec::with_capacity(batch + 64 * 1024),
            spare: None,
            offset,
            pending: None,
        }
    }

    async fn push(&mut self, data: &[u8]) -> Result<(), EngineError> {
        self.buf.extend_from_slice(data);
        if self.buf.len() >= self.batch {
            self.submit().await?;
        }
        Ok(())
    }

    async fn submit(&mut self) -> Result<(), EngineError> {
        self.wait_pending().await?;
        if self.buf.is_empty() {
            return Ok(());
        }
        let next = self
            .spare
            .take()
            .unwrap_or_else(|| Vec::with_capacity(self.batch + 64 * 1024));
        let full = std::mem::replace(&mut self.buf, next);
        let offset = self.offset;
        let end = offset + full.len() as u64;
        self.offset = end;
        let file = self.file.clone();
        let handle = tokio::task::spawn_blocking(move || {
            disk::write_at(&file, &full, offset)?;
            Ok(full)
        });
        self.pending = Some((handle, end));
        Ok(())
    }

    async fn wait_pending(&mut self) -> Result<(), EngineError> {
        if let Some((handle, end)) = self.pending.take() {
            let mut buf = handle
                .await
                .map_err(|e| EngineError::unknown(format!("writer: {e}")))??;
            buf.clear();
            self.spare = Some(buf);
            self.seg.written.store(end, Ordering::Release);
        }
        Ok(())
    }

    async fn flush(&mut self) -> Result<(), EngineError> {
        self.submit().await?;
        self.wait_pending().await
    }
}

/// Even split into at most `connections` pieces of at least `min_segment`, boundaries 4 KiB aligned.
pub fn initial_bounds(total: u64, connections: usize, min_segment: u64) -> Vec<u64> {
    let by_size = (total / min_segment.max(1)).max(1) as usize;
    let n = connections.max(1).min(by_size);
    let mut bounds = vec![0u64];
    for i in 1..n {
        let b = (total as u128 * i as u128 / n as u128) as u64 / ALIGN * ALIGN;
        if b > *bounds.last().unwrap() && b < total {
            bounds.push(b);
        }
    }
    bounds.push(total);
    bounds
}

fn load_files(
    part: &Path,
    sidecar_path: &Path,
    output: &Path,
    expected_total: i64,
) -> Result<(File, Option<HttpState>, StartMode), EngineError> {
    let part_len = disk::file_len(part);
    // The finished file was moved into place and its state dropped, but the completion was never
    // recorded: report that file instead of downloading it again.
    if part_len.is_none()
        && expected_total >= 0
        && disk::file_len(sidecar_path).is_none()
        && disk::file_len(output) == Some(expected_total as u64)
    {
        let file = std::fs::File::open(output)
            .map_err(|e| EngineError::io("cannot open finished file", &e))?;
        return Ok((
            file,
            None,
            StartMode::AlreadyComplete(expected_total as u64),
        ));
    }
    let state = match sidecar::load(sidecar_path) {
        Some(Sidecar::Http(h)) => Some(h),
        _ => None,
    };
    if let Some(st) = &state {
        if st.complete
            && part_len.is_none()
            && st.total >= 0
            && disk::file_len(output) == Some(st.total as u64)
        {
            let file = std::fs::File::open(output)
                .map_err(|e| EngineError::io("cannot open finished file", &e))?;
            return Ok((
                file,
                state.clone(),
                StartMode::AlreadyComplete(st.total as u64),
            ));
        }
        let durable_end = st.segments.iter().map(|s| s[2]).max().unwrap_or(0);
        let consistent = st.resumable
            && !st.segments.is_empty()
            && part_len.is_some_and(|len| len >= durable_end)
            && st.segments.iter().all(|s| s[0] <= s[2] && s[2] <= s[1]);
        if consistent {
            let file = disk::open_data_file(part, false)?;
            return Ok((file, state, StartMode::Resume));
        }
    }
    disk::remove_if_exists(sidecar_path)?;
    let file = disk::open_data_file(part, true)?;
    Ok((file, None, StartMode::Fresh))
}

/// Rename `.part` into place, make the rename durable, hash the result, drop the resume state.
fn finish_file(part: &Path, output: &Path, sidecar_path: &Path) -> Result<String, EngineError> {
    disk::ensure_parent(output)?;
    std::fs::rename(part, output)
        .map_err(|e| EngineError::io("cannot move finished file into place", &e))?;
    disk::sync_dir(output);
    let sha = disk::sha256_file(output)?;
    disk::remove_if_exists(sidecar_path)?;
    Ok(sha)
}

/// Validates that `request` addresses the same resource as the task's existing bytes.
pub async fn update_request(
    shared: &Arc<EngineShared>,
    spec: &NativeTaskSpec,
    request: RequestCtx,
) -> Result<NativeRefreshOutcome, EngineError> {
    let sidecar_path = disk::sidecar_path(&spec.state_dir, &spec.task_id);
    let part = disk::part_path(&spec.output_path);
    let (sp, pp) = (sidecar_path.clone(), part.clone());
    let (state, part_exists) = tokio::task::spawn_blocking(move || {
        let st = match sidecar::load(&sp) {
            Some(Sidecar::Http(h)) => Some(h),
            _ => None,
        };
        (st, pp.exists())
    })
    .await
    .map_err(|e| EngineError::unknown(e.to_string()))?;

    let known_total = state
        .as_ref()
        .map(|s| s.total)
        .filter(|&t| t >= 0)
        .unwrap_or(spec.total_bytes);
    let known = state
        .as_ref()
        .map(|s| s.validators.clone())
        .unwrap_or(Validators {
            etag: spec.etag.clone(),
            last_modified: spec.last_modified.clone(),
        });
    let resumable_progress = state
        .as_ref()
        .is_some_and(|s| s.resumable && s.durable_bytes() > 0)
        && part_exists;
    let sample = if resumable_progress {
        state.as_ref().and_then(|s| s.completed_range(SAMPLE_LEN))
    } else {
        None
    };

    let client = shared.client()?;
    let range = match sample {
        Some((off, len)) => (off, Some(off + len - 1)),
        None => (0, None),
    };
    let send = net::get(&client, &request, Some(range), None).send();
    let resp = match tokio::time::timeout(shared.tuning.probe_timeout, send).await {
        Err(_) => return Err(EngineError::network("timed out validating the new link")),
        Ok(Err(e)) => return Err(failure_to_error(net::classify_error(&e))),
        Ok(Ok(r)) => r,
    };
    let status = resp.status();
    if matches!(
        status,
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN | StatusCode::GONE
    ) {
        return Err(EngineError::new(
            NativeErrorCode::LinkExpired,
            format!("new link answered HTTP {}", status.as_u16()),
        ));
    }
    if status != StatusCode::OK && status != StatusCode::PARTIAL_CONTENT {
        return Ok(NativeRefreshOutcome::Mismatch {
            reason: format!("new link answered HTTP {}", status.as_u16()),
        });
    }
    let headers = resp.headers();
    let new_total = if status == StatusCode::PARTIAL_CONTENT {
        net::content_range(headers).and_then(|c| c.total)
    } else {
        if sample.is_some() {
            return Ok(NativeRefreshOutcome::Mismatch {
                reason: "new link does not support resuming from the downloaded position".into(),
            });
        }
        net::content_length(headers)
    };
    if known_total >= 0
        && let Some(t) = new_total
        && t as i64 != known_total
    {
        return Ok(NativeRefreshOutcome::Mismatch {
            reason: format!("size differs: {known_total} vs {t} bytes"),
        });
    }
    let fresh = Validators::from_headers(headers);
    if let Some(reason) = known.conflict_with(&fresh) {
        return Ok(NativeRefreshOutcome::Mismatch { reason });
    }
    if !known.confirms(&fresh)
        && let Some((off, len)) = sample
    {
        let body = net::read_body_limited(resp, (len + 1024) as usize)
            .await
            .map_err(failure_to_error)?;
        if body.len() as u64 != len {
            return Ok(NativeRefreshOutcome::Mismatch {
                reason: "new link returned a short sample".into(),
            });
        }
        let pp = part.clone();
        let on_disk = tokio::task::spawn_blocking(move || -> Result<Vec<u8>, EngineError> {
            let f = File::open(&pp).map_err(|e| EngineError::io("cannot open partial file", &e))?;
            let mut buf = vec![0u8; len as usize];
            disk::read_at(&f, &mut buf, off)?;
            Ok(buf)
        })
        .await
        .map_err(|e| EngineError::unknown(e.to_string()))??;
        if on_disk != body {
            return Ok(NativeRefreshOutcome::Mismatch {
                reason: "content of the new link differs".into(),
            });
        }
    }

    if let Some(mut st) = state {
        st.validators.merge_missing(&fresh);
        tokio::task::spawn_blocking(move || sidecar::store(&sidecar_path, &Sidecar::Http(st)))
            .await
            .map_err(|e| EngineError::unknown(e.to_string()))??;
    }
    shared.swap_request(&spec.task_id, request);
    Ok(NativeRefreshOutcome::Accepted)
}

fn failure_to_error(f: Failure) -> EngineError {
    match f {
        Failure::Fatal(e) => e,
        Failure::Expired(s) => EngineError::new(NativeErrorCode::LinkExpired, format!("HTTP {s}")),
        other => EngineError::network(other.describe()),
    }
}
