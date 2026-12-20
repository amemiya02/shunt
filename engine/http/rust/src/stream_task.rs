//! HLS / DASH download: segments are fetched concurrently (bounded by the task's connection cap) and
//! appended in order to one growing artifact per track. Resume is at segment granularity.

use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::{Duration, Instant};

use reqwest::StatusCode;
use tokio::sync::{mpsc, oneshot};
use tokio::task::JoinSet;
use url::Url;

use crate::disk;
use crate::engine::{EngineShared, Outcome, Progress, StopReason, TaskControl, Telemetry};
use crate::error::{EngineError, NativeErrorCode};
use crate::net::{self, Failure, RequestCtx};
use crate::retry::{self, DynLimiter};
use crate::sidecar::{self, Sidecar, StreamState, TrackProgress};
use crate::stream::{self, Resource, StreamPlan, TrackPlan};
use crate::{NativeEvent, NativeRefreshOutcome, NativeTaskKind, NativeTaskSpec, dash, hls};

/// Largest media segment held in memory while it waits for its turn to be appended. Real segments are a
/// few MiB; anything bigger is a whole file and must not be buffered with several in flight.
pub const SEGMENT_BUFFER_LIMIT: u64 = 64 << 20;

#[derive(Debug)]
enum Halt {
    Stopped,
    Refresh(u16),
    Fatal(EngineError),
}

/// Bytes received for a segment that is not yet in the artifact; subtracted from telemetry on drop.
struct Inflight {
    counter: Arc<AtomicU64>,
    n: u64,
}

impl Inflight {
    fn add(&mut self, n: u64) {
        self.n += n;
        self.counter.fetch_add(n, Ordering::AcqRel);
    }
}

impl Drop for Inflight {
    fn drop(&mut self) {
        self.counter.fetch_sub(self.n, Ordering::AcqRel);
    }
}

struct Fetched {
    body: Body,
    _inflight: Inflight,
}

enum Body {
    /// Waiting in memory until it is this segment's turn to be appended.
    Memory(Vec<u8>),
    /// Already streamed into the artifact at the track's end; the byte count.
    Written(u64),
}

impl Fetched {
    /// Bytes of a fetch made without a [Sink].
    fn into_memory(self) -> Vec<u8> {
        match self.body {
            Body::Memory(data) => data,
            Body::Written(_) => unreachable!("only fetches with a sink stream to disk"),
        }
    }
}

/// Destination of a whole-file segment: the track's artifact, from its current end.
struct Sink {
    file: Arc<File>,
    offset: u64,
}

impl Sink {
    /// Writes `buf` at `at` bytes past the start; with `last`, also cuts off whatever an earlier, longer
    /// attempt left behind (nothing after this segment has been appended yet). Returns the new length.
    async fn write(&self, at: u64, buf: Vec<u8>, last: bool) -> Result<u64, EngineError> {
        let file = self.file.clone();
        let pos = self.offset + at;
        let end = pos + buf.len() as u64;
        tokio::task::spawn_blocking(move || {
            disk::write_at(&file, &buf, pos)?;
            if last {
                file.set_len(end)
                    .map_err(|e| EngineError::io("cannot trim partial artifact", &e))?;
            }
            Ok(())
        })
        .await
        .map_err(|e| EngineError::unknown(e.to_string()))??;
        Ok(end - self.offset)
    }
}

struct TrackRt {
    plan: TrackPlan,
    path: PathBuf,
    file: Arc<File>,
    progress: Mutex<TrackProgress>,
    done: Vec<AtomicBool>,
    inits: tokio::sync::Mutex<HashMap<usize, Arc<Vec<u8>>>>,
}

pub struct StreamTask {
    shared: Arc<EngineShared>,
    id: String,
    kind: NativeTaskKind,
    variant_id: Option<String>,
    output: String,
    pub control: Arc<TaskControl>,
    request: Arc<RwLock<RequestCtx>>,
    sidecar: PathBuf,
    saved: Mutex<Option<StreamState>>,
    tracks: OnceLock<Vec<Arc<TrackRt>>>,
    container: OnceLock<String>,
    signature: AtomicU64,
    exact_total: AtomicBool,
    limiter: DynLimiter,
    cap: AtomicUsize,
    max_cap: usize,
    last_throttle: Mutex<Instant>,
    last_progress: Mutex<Instant>,
    failures: AtomicU32,
    inflight: Arc<AtomicU64>,
    base_downloaded: u64,
    total: AtomicI64,
    last_meta: Mutex<Option<(i64, Instant)>>,
    keys: tokio::sync::Mutex<HashMap<Url, [u8; 16]>>,
}

pub async fn launch(shared: &Arc<EngineShared>, spec: NativeTaskSpec) {
    match StreamTask::load(shared, &spec).await {
        Ok((task, flush_rx)) => {
            let run = task.clone().run(flush_rx);
            shared.launch(
                spec.task_id.clone(),
                task.control.clone(),
                task.clone(),
                task.request.clone(),
                task.base_downloaded,
                run,
            );
        }
        Err(e) => shared.fail_before_launch(&spec.task_id, e),
    }
}

fn artifact_path(output: &str, index: usize) -> PathBuf {
    if index == 0 {
        disk::part_path(output)
    } else {
        disk::audio_part_path(output)
    }
}

impl StreamTask {
    async fn load(
        shared: &Arc<EngineShared>,
        spec: &NativeTaskSpec,
    ) -> Result<(Arc<Self>, mpsc::UnboundedReceiver<oneshot::Sender<()>>), EngineError> {
        let request = RequestCtx::from_native(&spec.request)?;
        let sidecar_path = disk::sidecar_path(&spec.state_dir, &spec.task_id);
        let sp = sidecar_path.clone();
        let saved = tokio::task::spawn_blocking(move || match sidecar::load(&sp) {
            Some(Sidecar::Stream(s)) => Some(s),
            _ => None,
        })
        .await
        .map_err(|e| EngineError::unknown(e.to_string()))?;
        let base_downloaded = saved
            .as_ref()
            .map(|s| s.tracks.iter().map(|t| t.written_bytes).sum())
            .unwrap_or(0);
        let max_cap = (spec.connections.max(1) as usize).min(shared.tuning.max_connections);
        let (control, flush_rx) = TaskControl::new();
        let now = Instant::now();
        let task = Arc::new(Self {
            shared: shared.clone(),
            id: spec.task_id.clone(),
            kind: spec.kind,
            variant_id: spec.variant_id.clone(),
            output: spec.output_path.clone(),
            control,
            request: Arc::new(RwLock::new(request)),
            sidecar: sidecar_path,
            saved: Mutex::new(saved),
            tracks: OnceLock::new(),
            container: OnceLock::new(),
            signature: AtomicU64::new(0),
            exact_total: AtomicBool::new(false),
            limiter: DynLimiter::new(),
            cap: AtomicUsize::new(max_cap),
            max_cap,
            last_throttle: Mutex::new(now),
            last_progress: Mutex::new(now),
            failures: AtomicU32::new(0),
            inflight: Arc::new(AtomicU64::new(0)),
            base_downloaded,
            total: AtomicI64::new(-1),
            last_meta: Mutex::new(None),
            keys: tokio::sync::Mutex::new(HashMap::new()),
        });
        Ok((task, flush_rx))
    }

    fn tracks(&self) -> &[Arc<TrackRt>] {
        self.tracks.get().map(Vec::as_slice).unwrap_or(&[])
    }

    async fn run(
        self: Arc<Self>,
        mut flush_rx: mpsc::UnboundedReceiver<oneshot::Sender<()>>,
    ) -> Outcome {
        if let Some(outcome) = self.already_complete().await {
            return outcome;
        }
        let plan = match self.resolve_plan().await {
            Ok(p) => p,
            Err(o) => return o,
        };
        if let Err(e) = self.setup(plan).await {
            return Outcome::Failed(e);
        }

        let mut set = JoinSet::new();
        for i in 0..self.tracks().len() {
            set.spawn(self.clone().track_loop(i));
        }
        let mut checkpoint = tokio::time::interval(self.shared.tuning.checkpoint_interval);
        checkpoint.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        checkpoint.tick().await;
        let mut tick = tokio::time::interval(Duration::from_millis(500));
        loop {
            tokio::select! {
                j = set.join_next() => if j.is_none() { break },
                Some(ack) = flush_rx.recv() => {
                    if let Err(e) = self.checkpoint(false).await {
                        self.control.stop(StopReason::Fatal(e));
                    }
                    let _ = ack.send(());
                }
                _ = checkpoint.tick() => {
                    if let Err(e) = self.checkpoint(false).await {
                        self.control.stop(StopReason::Fatal(e));
                    }
                    let interval = self.shared.tuning.checkpoint_interval;
                    checkpoint.reset_after(if self.shared.thermal() { interval * 2 } else { interval });
                }
                _ = tick.tick() => self.maybe_recover(),
            }
        }

        let reason = self.control.reason();
        let complete = self
            .tracks()
            .iter()
            .all(|t| t.progress.lock().unwrap().written_segments >= t.plan.segments.len());
        if reason.is_none() && complete {
            if let Err(e) = self.checkpoint(true).await {
                return Outcome::Failed(e);
            }
            let total: u64 = self
                .tracks()
                .iter()
                .map(|t| t.progress.lock().unwrap().written_bytes)
                .sum();
            return Outcome::Completed {
                artifacts: self
                    .tracks()
                    .iter()
                    .map(|t| t.path.to_string_lossy().into_owned())
                    .collect(),
                total,
                sha256: None,
                container: self.container.get().cloned().unwrap_or_else(|| "ts".into()),
            };
        }
        if reason != Some(StopReason::Removed)
            && let Err(e) = self.checkpoint(false).await
            && reason.is_none()
        {
            return Outcome::Failed(e);
        }
        match reason {
            None => Outcome::Failed(EngineError::unknown(
                "stream download stopped without completing",
            )),
            r => Outcome::from_stop(r),
        }
    }

    /// A previous run finished and reported; the artifacts are still waiting for the controller's remux.
    async fn already_complete(&self) -> Option<Outcome> {
        let saved = self.saved.lock().unwrap().clone()?;
        if !saved.complete {
            return None;
        }
        let output = self.output.clone();
        let tracks = saved.tracks.clone();
        let intact = tokio::task::spawn_blocking(move || {
            tracks
                .iter()
                .enumerate()
                .all(|(i, t)| disk::file_len(&artifact_path(&output, i)) == Some(t.written_bytes))
        })
        .await
        .unwrap_or(false);
        if !intact {
            *self.saved.lock().unwrap() = None;
            return None;
        }
        Some(Outcome::Completed {
            artifacts: (0..saved.tracks.len())
                .map(|i| {
                    artifact_path(&self.output, i)
                        .to_string_lossy()
                        .into_owned()
                })
                .collect(),
            total: saved.tracks.iter().map(|t| t.written_bytes).sum(),
            sha256: None,
            container: saved.container,
        })
    }

    async fn resolve_plan(&self) -> Result<StreamPlan, Outcome> {
        let mut attempt = 0u32;
        loop {
            if self.control.is_stopping() {
                return Err(Outcome::from_stop(self.control.reason()));
            }
            let client = self.shared.client().map_err(Outcome::Failed)?;
            let req = self.request.read().unwrap().clone();
            let vid = self.variant_id.as_deref();
            let fut = async {
                match self.kind {
                    NativeTaskKind::Dash => dash::plan(&client, &req, vid).await,
                    _ => hls::plan(&client, &req, vid).await,
                }
            };
            let result = tokio::select! {
                _ = self.control.cancel.cancelled() => continue,
                r = fut => r,
            };
            let wait = match result {
                Ok(plan) => return Ok(plan),
                Err(Failure::Expired(s)) => return Err(Outcome::NeedsRefresh(s)),
                Err(Failure::Fatal(e)) => return Err(Outcome::Failed(e)),
                Err(Failure::Throttled { retry_after, .. }) => {
                    attempt += 1;
                    retry_after.unwrap_or_else(|| self.backoff(attempt))
                }
                Err(Failure::Transient(m)) => {
                    attempt += 1;
                    if self.should_give_up(attempt) {
                        return Err(Outcome::Failed(EngineError::network(m)));
                    }
                    self.backoff(attempt)
                }
            };
            if self.should_give_up(attempt) {
                return Err(Outcome::Failed(EngineError::network(
                    "cannot fetch the playlist",
                )));
            }
            tokio::select! {
                _ = self.control.cancel.cancelled() => {}
                _ = tokio::time::sleep(wait) => {}
            }
        }
    }

    async fn setup(&self, plan: StreamPlan) -> Result<(), EngineError> {
        let signature = plan.signature();
        let saved = self.saved.lock().unwrap().take();
        let resume = match saved {
            Some(s)
                if s.signature == signature
                    && s.tracks.len() == plan.tracks.len()
                    && s.variant_id == self.variant_id =>
            {
                Some(s)
            }
            Some(s)
                if s.tracks.iter().any(|t| t.written_segments > 0)
                    && s.variant_id == self.variant_id =>
            {
                return Err(EngineError::file_changed(
                    "the playlist changed since the download started",
                ));
            }
            _ => None,
        };
        let output = self.output.clone();
        let progress: Vec<TrackProgress> = plan
            .tracks
            .iter()
            .enumerate()
            .map(|(i, t)| {
                let mut p = resume
                    .as_ref()
                    .and_then(|r| r.tracks.get(i).cloned())
                    .unwrap_or_default();
                p.segments = t.segments.len();
                p.written_segments = p.written_segments.min(t.segments.len());
                p
            })
            .collect();
        let track_count = plan.tracks.len();
        let lens: Vec<u64> = progress.iter().map(|p| p.written_bytes).collect();
        let files = tokio::task::spawn_blocking(move || -> Result<Vec<File>, EngineError> {
            let mut files = Vec::new();
            for (i, len) in lens.iter().enumerate() {
                let path = artifact_path(&output, i);
                let f = disk::open_data_file(&path, *len == 0)?;
                f.set_len(*len)
                    .map_err(|e| EngineError::io("cannot trim partial artifact", &e))?;
                files.push(f);
            }
            if track_count < 2 {
                disk::remove_if_exists(&artifact_path(&output, 1))?;
            }
            Ok(files)
        })
        .await
        .map_err(|e| EngineError::unknown(e.to_string()))??;

        let exact: Option<u64> = plan.tracks.iter().map(TrackPlan::exact_size).sum();
        let mut tracks = Vec::new();
        for (i, ((plan_track, file), p)) in
            plan.tracks.into_iter().zip(files).zip(progress).enumerate()
        {
            let done = (0..plan_track.segments.len())
                .map(|k| AtomicBool::new(k < p.written_segments))
                .collect();
            tracks.push(Arc::new(TrackRt {
                path: artifact_path(&self.output, i),
                plan: plan_track,
                file: Arc::new(file),
                progress: Mutex::new(p),
                done,
                inits: tokio::sync::Mutex::new(HashMap::new()),
            }));
        }
        let _ = self.tracks.set(tracks);
        let _ = self.container.set(plan.container);
        self.signature.store(signature, Ordering::Release);
        if let Some(total) = exact {
            self.exact_total.store(true, Ordering::Release);
            self.total.store(total as i64, Ordering::Release);
            self.emit_meta(total as i64, true);
        } else {
            self.update_estimate();
        }
        self.checkpoint(false).await
    }

    fn effective_cap(&self) -> usize {
        let cap = self.cap.load(Ordering::Acquire).max(1);
        if self.shared.thermal() {
            (cap / 2).max(1)
        } else {
            cap
        }
    }

    fn backoff(&self, attempt: u32) -> Duration {
        let t = &self.shared.tuning;
        retry::backoff(attempt.saturating_sub(1), t.backoff_base, t.backoff_max)
    }

    fn should_give_up(&self, failures: u32) -> bool {
        failures >= self.shared.tuning.min_failures
            && self.last_progress.lock().unwrap().elapsed() >= self.shared.tuning.stall_timeout
    }

    fn on_throttle(&self) {
        let live = self.limiter.active().max(1);
        let _ = self
            .cap
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |c| {
                Some(c.saturating_sub(1).min(live).max(1))
            });
        *self.last_throttle.lock().unwrap() = Instant::now();
    }

    fn maybe_recover(&self) {
        let mut last = self.last_throttle.lock().unwrap();
        if self.cap.load(Ordering::Acquire) < self.max_cap
            && last.elapsed() >= self.shared.tuning.recover_after
        {
            self.cap.fetch_add(1, Ordering::AcqRel);
            *last = Instant::now();
            self.limiter.wake();
        }
    }

    async fn track_loop(self: Arc<Self>, ti: usize) {
        let track = self.tracks()[ti].clone();
        let n = track.plan.segments.len();
        let mut next_write = track.progress.lock().unwrap().written_segments;
        let mut next_issue = next_write;
        let mut ready: BTreeMap<usize, Fetched> = BTreeMap::new();
        let mut set: JoinSet<(usize, Result<Fetched, Halt>)> = JoinSet::new();
        let window = (self.max_cap * 4).max(8);
        'outer: while next_write < n {
            while next_issue < n && next_issue < next_write + window && set.len() < self.max_cap * 2
            {
                let whole = track.plan.segments[next_issue].whole_file;
                // Streamed to the artifact's end, so it waits until everything before it is written.
                if whole && next_issue != next_write {
                    break;
                }
                let me = self.clone();
                let t = track.clone();
                let i = next_issue;
                set.spawn(async move {
                    let r = if whole {
                        me.fetch_into(&t, i).await
                    } else {
                        me.fetch(&t.plan.segments[i].res).await
                    };
                    (i, r)
                });
                next_issue += 1;
            }
            let joined = tokio::select! {
                _ = self.control.cancel.cancelled() => break,
                j = set.join_next() => j,
            };
            let (i, result) = match joined {
                Some(Ok(v)) => v,
                Some(Err(e)) => {
                    self.control
                        .stop(StopReason::Fatal(EngineError::unknown(format!(
                            "segment task failed: {e}"
                        ))));
                    break;
                }
                None => break,
            };
            match result {
                Ok(f) => {
                    track.done[i].store(true, Ordering::Release);
                    ready.insert(i, f);
                }
                Err(Halt::Stopped) => break,
                Err(Halt::Refresh(s)) => {
                    self.control.stop(StopReason::NeedsRefresh(s));
                    break;
                }
                Err(Halt::Fatal(e)) => {
                    self.control.stop(StopReason::Fatal(e));
                    break;
                }
            }
            while let Some(f) = ready.remove(&next_write) {
                match self.write_segment(&track, next_write, f).await {
                    Ok(()) => next_write += 1,
                    Err(Halt::Fatal(e)) => {
                        self.control.stop(StopReason::Fatal(e));
                        break 'outer;
                    }
                    Err(Halt::Refresh(s)) => {
                        self.control.stop(StopReason::NeedsRefresh(s));
                        break 'outer;
                    }
                    Err(Halt::Stopped) => break 'outer,
                }
            }
            self.update_estimate();
        }
        set.abort_all();
        while set.join_next().await.is_some() {}
        for (i, _) in ready {
            track.done[i].store(false, Ordering::Release);
        }
    }

    async fn write_segment(
        &self,
        track: &TrackRt,
        index: usize,
        fetched: Fetched,
    ) -> Result<(), Halt> {
        let seg = &track.plan.segments[index];
        let (offset, last_init) = {
            let p = track.progress.lock().unwrap();
            (p.written_bytes, p.last_init)
        };
        let Fetched { body, _inflight } = fetched;
        let written = match body {
            Body::Written(n) => n,
            Body::Memory(data) => {
                let init = match seg.init {
                    Some(i) if Some(i) != last_init => Some(self.init_bytes(track, i).await?),
                    _ => None,
                };
                let file = track.file.clone();
                tokio::task::spawn_blocking(move || -> Result<u64, EngineError> {
                    let mut off = offset;
                    if let Some(init) = init {
                        disk::write_at(&file, &init, off)?;
                        off += init.len() as u64;
                    }
                    disk::write_at(&file, &data, off)?;
                    Ok(off + data.len() as u64 - offset)
                })
                .await
                .map_err(|e| Halt::Fatal(EngineError::unknown(e.to_string())))?
                .map_err(Halt::Fatal)?
            }
        };
        {
            let mut p = track.progress.lock().unwrap();
            p.written_segments = index + 1;
            p.written_bytes += written;
            if seg.init.is_some() {
                p.last_init = seg.init;
            }
        }
        *self.last_progress.lock().unwrap() = Instant::now();
        drop(_inflight);
        Ok(())
    }

    async fn init_bytes(&self, track: &TrackRt, index: usize) -> Result<Arc<Vec<u8>>, Halt> {
        let mut cache = track.inits.lock().await;
        if let Some(b) = cache.get(&index) {
            return Ok(b.clone());
        }
        let fetched = self.fetch(&track.plan.inits[index]).await?;
        let bytes = Arc::new(fetched.into_memory());
        cache.insert(index, bytes.clone());
        Ok(bytes)
    }

    /// Fetches into memory and, when needed, decrypts one resource, retrying transient failures.
    async fn fetch(&self, res: &Resource) -> Result<Fetched, Halt> {
        let mut fetched = self.fetch_plain(res, None).await?;
        if let Some(k) = &res.key
            && let Body::Memory(data) = &mut fetched.body
        {
            let key = self.key(&k.uri).await?;
            stream::decrypt_aes128(&key, &k.iv, data).map_err(Halt::Fatal)?;
        }
        Ok(fetched)
    }

    /// Streams a whole-file segment into the artifact at the track's end. Only started once every earlier
    /// segment of the track is written; later ones are appended after it commits.
    async fn fetch_into(&self, track: &TrackRt, index: usize) -> Result<Fetched, Halt> {
        let sink = Sink {
            file: track.file.clone(),
            offset: track.progress.lock().unwrap().written_bytes,
        };
        self.fetch_plain(&track.plan.segments[index].res, Some(&sink))
            .await
    }

    async fn key(&self, uri: &Url) -> Result<[u8; 16], Halt> {
        let mut keys = self.keys.lock().await;
        if let Some(k) = keys.get(uri) {
            return Ok(*k);
        }
        let data = self
            .fetch_plain(
                &Resource {
                    url: uri.clone(),
                    range: None,
                    key: None,
                },
                None,
            )
            .await?
            .into_memory();
        let key: [u8; 16] = data.as_slice().try_into().map_err(|_| {
            Halt::Fatal(EngineError::unsupported(format!(
                "AES-128 key has {} bytes, expected 16",
                data.len()
            )))
        })?;
        keys.insert(uri.clone(), key);
        Ok(key)
    }

    async fn fetch_plain(&self, res: &Resource, sink: Option<&Sink>) -> Result<Fetched, Halt> {
        let mut attempt = 0u32;
        loop {
            if self.control.is_stopping() {
                return Err(Halt::Stopped);
            }
            let permit = tokio::select! {
                _ = self.control.cancel.cancelled() => return Err(Halt::Stopped),
                p = self.limiter.acquire(|| self.effective_cap()) => p,
            };
            let result = self.fetch_once(res, sink).await;
            drop(permit);
            let failure = match result {
                Ok(f) => {
                    if self.failures.load(Ordering::Relaxed) != 0 {
                        self.failures.store(0, Ordering::Relaxed);
                    }
                    return Ok(f);
                }
                Err(None) => return Err(Halt::Stopped),
                Err(Some(f)) => f,
            };
            let wait = match failure {
                Failure::Expired(s) => return Err(Halt::Refresh(s)),
                Failure::Fatal(e) => return Err(Halt::Fatal(e)),
                Failure::Throttled {
                    retry_after,
                    status,
                } => {
                    self.on_throttle();
                    attempt += 1;
                    let n = self.failures.fetch_add(1, Ordering::AcqRel) + 1;
                    if self.should_give_up(n) {
                        let what = status
                            .map(|s| format!("HTTP {s}"))
                            .unwrap_or_else(|| "connection refused".into());
                        return Err(Halt::Fatal(EngineError::network(format!(
                            "server keeps refusing: {what}"
                        ))));
                    }
                    retry_after.unwrap_or_else(|| self.backoff(attempt))
                }
                Failure::Transient(m) => {
                    attempt += 1;
                    let n = self.failures.fetch_add(1, Ordering::AcqRel) + 1;
                    if self.should_give_up(n) {
                        return Err(Halt::Fatal(EngineError::network(m)));
                    }
                    self.backoff(attempt)
                }
            };
            tokio::select! {
                _ = self.control.cancel.cancelled() => return Err(Halt::Stopped),
                _ = tokio::time::sleep(wait) => {}
            }
        }
    }

    /// One attempt. `Err(None)` means the task is stopping. Without a sink the body is buffered, up to
    /// [SEGMENT_BUFFER_LIMIT]; with one it is streamed into the artifact.
    async fn fetch_once(
        &self,
        res: &Resource,
        sink: Option<&Sink>,
    ) -> Result<Fetched, Option<Failure>> {
        let want = res.range.map(|(_, l)| l);
        if sink.is_none() && want.is_some_and(|w| w > SEGMENT_BUFFER_LIMIT) {
            return Err(Some(Failure::Fatal(segment_too_large())));
        }
        let client = self.shared.client().map_err(|e| Some(Failure::Fatal(e)))?;
        let req = self.request.read().unwrap().for_url(&res.url);
        let range = res.range.map(|(o, l)| (o, Some(o + l.max(1) - 1)));
        let send = net::get(&client, &req, range, None).send();
        let mut resp = tokio::select! {
            _ = self.control.cancel.cancelled() => return Err(None),
            r = send => r.map_err(|e| Some(net::classify_error(&e)))?,
        };
        let status = resp.status();
        if status != StatusCode::OK && status != StatusCode::PARTIAL_CONTENT {
            return Err(Some(net::classify_status(&resp)));
        }
        let skip = match (res.range, status) {
            (Some((o, _)), StatusCode::OK) => o,
            _ => 0,
        };
        let mut inflight = Inflight {
            counter: self.inflight.clone(),
            n: 0,
        };
        let batch = self.shared.tuning.write_batch;
        let mut data = Vec::with_capacity(match sink {
            Some(_) => batch,
            None => want.unwrap_or(1 << 20) as usize,
        });
        let mut streamed = 0u64;
        let mut seen = 0u64;
        loop {
            let chunk = tokio::select! {
                biased;
                _ = self.control.cancel.cancelled() => return Err(None),
                c = resp.chunk() => c.map_err(|e| Some(net::classify_error(&e)))?,
            };
            let Some(chunk) = chunk else { break };
            let mut slice: &[u8] = &chunk;
            if seen < skip {
                let drop_n = ((skip - seen) as usize).min(slice.len());
                slice = &slice[drop_n..];
                seen += drop_n as u64;
            }
            if let Some(w) = want {
                let room = w.saturating_sub(streamed + data.len() as u64) as usize;
                slice = &slice[..slice.len().min(room)];
            }
            data.extend_from_slice(slice);
            if sink.is_none() && data.len() as u64 > SEGMENT_BUFFER_LIMIT {
                return Err(Some(Failure::Fatal(segment_too_large())));
            }
            inflight.add(chunk.len() as u64);
            *self.last_progress.lock().unwrap() = Instant::now();
            tokio::select! {
                biased;
                _ = self.control.cancel.cancelled() => return Err(None),
                _ = self.shared.limiter.acquire(chunk.len()) => {}
            }
            if let Some(s) = sink
                && data.len() >= batch
            {
                streamed = s
                    .write(streamed, std::mem::take(&mut data), false)
                    .await
                    .map_err(|e| Some(Failure::Fatal(e)))?;
            }
            if want.is_some_and(|w| streamed + data.len() as u64 >= w) {
                break;
            }
        }
        let got = streamed + data.len() as u64;
        if let Some(w) = want
            && got < w
        {
            return Err(Some(Failure::Transient(format!(
                "segment truncated at {got} of {w} bytes"
            ))));
        }
        let body = match sink {
            Some(s) => Body::Written(
                s.write(streamed, data, true)
                    .await
                    .map_err(|e| Some(Failure::Fatal(e)))?,
            ),
            None => Body::Memory(data),
        };
        Ok(Fetched {
            body,
            _inflight: inflight,
        })
    }

    fn update_estimate(&self) {
        if self.exact_total.load(Ordering::Acquire) {
            return;
        }
        let mut estimate = 0u64;
        for t in self.tracks() {
            let p = t.progress.lock().unwrap();
            if p.written_segments == 0 {
                return;
            }
            let avg = p.written_bytes / p.written_segments as u64;
            estimate += p.written_bytes + avg * (t.plan.segments.len() - p.written_segments) as u64;
        }
        if estimate == 0 {
            return;
        }
        self.total.store(estimate as i64, Ordering::Release);
        self.emit_meta(estimate as i64, false);
    }

    /// MetadataChanged for exact totals immediately; for estimates only on a >10 % change, at most every 5 s.
    fn emit_meta(&self, total: i64, exact: bool) {
        let mut last = self.last_meta.lock().unwrap();
        let due = match *last {
            None => true,
            Some((prev, at)) => {
                exact
                    || ((total - prev).abs() * 10 > prev.max(1)
                        && at.elapsed() >= Duration::from_secs(5))
            }
        };
        if due {
            *last = Some((total, Instant::now()));
            self.shared.emit(NativeEvent::MetadataChanged {
                task_id: self.id.clone(),
                total_bytes: total,
                file_name: None,
            });
        }
    }

    async fn checkpoint(&self, complete: bool) -> Result<(), EngineError> {
        let tracks = self.tracks();
        if tracks.is_empty() {
            return Ok(());
        }
        let progress: Vec<TrackProgress> = tracks
            .iter()
            .map(|t| t.progress.lock().unwrap().clone())
            .collect();
        let files: Vec<Arc<File>> = tracks.iter().map(|t| t.file.clone()).collect();
        let state = StreamState {
            version: sidecar::VERSION,
            variant_id: self.variant_id.clone(),
            signature: self.signature.load(Ordering::Acquire),
            container: self.container.get().cloned().unwrap_or_default(),
            tracks: progress,
            complete,
        };
        let path = self.sidecar.clone();
        tokio::task::spawn_blocking(move || {
            for f in &files {
                disk::sync_data(f)?;
            }
            sidecar::store(&path, &Sidecar::Stream(state))
        })
        .await
        .map_err(|e| EngineError::unknown(format!("checkpoint failed: {e}")))?
    }
}

impl Telemetry for StreamTask {
    fn progress(&self) -> Progress {
        let inflight = self.inflight.load(Ordering::Acquire);
        let tracks = self.tracks();
        if tracks.is_empty() {
            return Progress {
                downloaded: self.base_downloaded + inflight,
                total: -1,
                connections: self.limiter.active(),
                segments: Vec::new(),
                pieces: None,
            };
        }
        let mut downloaded = inflight;
        let mut pieces = Vec::new();
        for t in tracks {
            downloaded += t.progress.lock().unwrap().written_bytes;
            pieces.extend(t.done.iter().map(|d| d.load(Ordering::Acquire) as u8));
        }
        Progress {
            downloaded,
            total: self.total.load(Ordering::Acquire),
            connections: self.limiter.active(),
            segments: Vec::new(),
            pieces: Some(pieces),
        }
    }
}

fn segment_too_large() -> EngineError {
    EngineError::unsupported(format!(
        "media segment larger than {} MiB",
        SEGMENT_BUFFER_LIMIT >> 20
    ))
}

/// Re-resolves the playlist with `request` and accepts it only if the segment layout is unchanged.
pub async fn update_request(
    shared: &Arc<EngineShared>,
    spec: &NativeTaskSpec,
    request: RequestCtx,
) -> Result<NativeRefreshOutcome, EngineError> {
    let sp = disk::sidecar_path(&spec.state_dir, &spec.task_id);
    let saved = tokio::task::spawn_blocking(move || match sidecar::load(&sp) {
        Some(Sidecar::Stream(s)) => Some(s),
        _ => None,
    })
    .await
    .map_err(|e| EngineError::unknown(e.to_string()))?;
    let client = shared.client()?;
    let vid = spec.variant_id.as_deref();
    let fut = async {
        match spec.kind {
            NativeTaskKind::Dash => dash::plan(&client, &request, vid).await,
            _ => hls::plan(&client, &request, vid).await,
        }
    };
    let plan = match tokio::time::timeout(shared.tuning.probe_timeout, fut).await {
        Err(_) => return Err(EngineError::network("timed out validating the new link")),
        Ok(Ok(p)) => p,
        Ok(Err(Failure::Expired(s))) => {
            return Err(EngineError::new(
                NativeErrorCode::LinkExpired,
                format!("new link answered HTTP {s}"),
            ));
        }
        Ok(Err(Failure::Fatal(e))) => {
            return Ok(NativeRefreshOutcome::Mismatch { reason: e.message });
        }
        Ok(Err(other)) => return Err(EngineError::network(other.describe())),
    };
    if let Some(s) = saved
        && s.signature != plan.signature()
    {
        return Ok(NativeRefreshOutcome::Mismatch {
            reason: "the new playlist has a different segment layout".into(),
        });
    }
    shared.swap_request(&spec.task_id, request);
    Ok(NativeRefreshOutcome::Accepted)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::NativeRequest;

    /// Segment and key URLs of one playlist: only those on the original request's exact origin get the
    /// credentials, whatever the host labels look like.
    #[test]
    fn credentials_reach_only_the_original_origin() {
        let original = RequestCtx::from_native(&NativeRequest {
            url: "https://media.example.co.uk/watch/index.m3u8".into(),
            headers: [
                ("Cookie", "s=1"),
                ("Authorization", "Bearer t"),
                ("Referer", "https://media.example.co.uk/watch"),
            ]
            .into_iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect(),
        })
        .unwrap();
        let mut playlist = String::from("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
        let cases = [
            ("https://evil.co.uk/x", false),
            ("https://media.example.co.uk:8443/x", false),
            ("http://media.example.co.uk/x", false),
            ("https://cdn.example.co.uk/x", false),
            ("/x", true),
        ];
        for (i, (prefix, _)) in cases.iter().enumerate() {
            playlist.push_str(&format!(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"{prefix}/k{i}\"\n#EXTINF:4,\n{prefix}/s{i}.ts\n"
            ));
        }
        playlist.push_str("#EXT-X-ENDLIST\n");
        let hls::Playlist::Media(m) = hls::parse(&playlist, &original.url).unwrap() else {
            panic!("media playlist expected");
        };
        let has_credentials = |url: &Url| {
            let h = original.for_url(url).headers;
            assert!(h.iter().any(|(k, _)| k == "Referer"), "{url}");
            h.iter().any(|(k, _)| k == "Cookie" || k == "Authorization")
        };
        for (seg, (prefix, expected)) in m.segments.iter().zip(cases) {
            let key = seg.key.as_ref().unwrap().uri.as_ref().unwrap();
            assert_eq!(has_credentials(&seg.uri), expected, "segment {prefix}");
            assert_eq!(has_credentials(key), expected, "key {prefix}");
        }
    }
}
