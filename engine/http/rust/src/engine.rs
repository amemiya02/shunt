//! Engine object: runtime, shared configuration, task registry, event queue.

use std::collections::HashMap;
use std::future::Future;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::Duration;

use reqwest::Client;
use tokio::runtime::{Handle, Runtime};
use tokio::sync::{mpsc, oneshot, watch};
use tokio_util::sync::CancellationToken;

use crate::error::{EngineError, NativeErrorCode};
pub use crate::http_task::TaskStats;
use crate::net::RequestCtx;
use crate::ratelimit::RateLimiter;
use crate::telemetry::{self, SpeedMeter};
use crate::{
    NativeConfig, NativeEvent, NativeProbeResult, NativeRefreshOutcome, NativeRequest,
    NativeSegment, NativeSnapshot, NativeTaskKind, NativeTaskSpec, disk, http_task, probe,
    stream_task,
};

/// Timing and sizing knobs. Defaults are the production values.
#[derive(Debug, Clone)]
pub struct Tuning {
    pub min_segment: u64,
    pub steal_min_bytes: u64,
    pub steal_min_secs: f64,
    pub write_batch: usize,
    pub checkpoint_interval: Duration,
    pub backoff_base: Duration,
    pub backoff_max: Duration,
    /// Fail with NETWORK when nothing was received for this long while errors keep happening.
    pub stall_timeout: Duration,
    pub min_failures: u32,
    /// Raise a lowered connection cap by one after this long without throttling.
    pub recover_after: Duration,
    pub probe_timeout: Duration,
    pub max_connections: usize,
}

impl Default for Tuning {
    fn default() -> Self {
        Self {
            min_segment: 1 << 20,
            steal_min_bytes: 1 << 20,
            steal_min_secs: 4.0,
            write_batch: 256 * 1024,
            checkpoint_interval: Duration::from_secs(2),
            backoff_base: Duration::from_millis(500),
            backoff_max: Duration::from_secs(30),
            stall_timeout: Duration::from_secs(120),
            min_failures: 6,
            recover_after: Duration::from_secs(10),
            probe_timeout: Duration::from_secs(30),
            max_connections: 32,
        }
    }
}

/// Why a running task was asked to stop.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StopReason {
    Pause,
    Removed,
    NeedsRefresh(u16),
    Fatal(EngineError),
}

/// Cancellation plus the first reason recorded for it.
pub struct TaskControl {
    pub cancel: CancellationToken,
    reason: Mutex<Option<StopReason>>,
    flush_tx: mpsc::UnboundedSender<oneshot::Sender<()>>,
}

impl TaskControl {
    pub fn new() -> (Arc<Self>, mpsc::UnboundedReceiver<oneshot::Sender<()>>) {
        let (flush_tx, flush_rx) = mpsc::unbounded_channel();
        (
            Arc::new(Self {
                cancel: CancellationToken::new(),
                reason: Mutex::new(None),
                flush_tx,
            }),
            flush_rx,
        )
    }

    pub fn stop(&self, reason: StopReason) {
        {
            let mut r = self.reason.lock().unwrap();
            if r.is_none() {
                *r = Some(reason);
            }
        }
        self.cancel.cancel();
    }

    pub fn reason(&self) -> Option<StopReason> {
        self.reason.lock().unwrap().clone()
    }

    pub fn is_stopping(&self) -> bool {
        self.cancel.is_cancelled()
    }
}

/// How a task run ended.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Outcome {
    Completed {
        artifacts: Vec<String>,
        total: u64,
        sha256: Option<String>,
        container: String,
    },
    Failed(EngineError),
    NeedsRefresh(u16),
    Stopped,
}

impl Outcome {
    pub fn from_stop(reason: Option<StopReason>) -> Self {
        match reason {
            Some(StopReason::Fatal(e)) => Outcome::Failed(e),
            Some(StopReason::NeedsRefresh(s)) => Outcome::NeedsRefresh(s),
            _ => Outcome::Stopped,
        }
    }
}

/// Live numbers a task exposes to `snapshots()`.
pub struct Progress {
    pub downloaded: u64,
    pub total: i64,
    pub connections: usize,
    pub segments: Vec<NativeSegment>,
    pub pieces: Option<Vec<u8>>,
}

pub trait Telemetry: Send + Sync {
    fn progress(&self) -> Progress;
}

pub struct TaskHandle {
    pub id: String,
    pub control: Arc<TaskControl>,
    request: Arc<RwLock<RequestCtx>>,
    telemetry: OnceLock<Arc<dyn Telemetry>>,
    speed: Mutex<SpeedMeter>,
    done: watch::Receiver<bool>,
}

impl TaskHandle {
    fn snapshot(&self) -> Option<NativeSnapshot> {
        let p = self.telemetry.get()?.progress();
        let speed = self.speed.lock().unwrap().sample(p.downloaded);
        Some(NativeSnapshot {
            task_id: self.id.clone(),
            downloaded_bytes: p.downloaded as i64,
            total_bytes: p.total,
            speed_bps: speed as i64,
            eta_seconds: telemetry::eta(p.total, p.downloaded, speed),
            connections: p.connections as i32,
            segments: telemetry::compact_segments(p.segments),
            pieces: p.pieces,
        })
    }

    async fn wait_done(&self) {
        let mut rx = self.done.clone();
        let _ = rx.wait_for(|d| *d).await;
    }
}

/// State shared by the engine object and every task future.
pub struct EngineShared {
    pub handle: Handle,
    pub tuning: Tuning,
    pub limiter: RateLimiter,
    client: RwLock<Result<Client, EngineError>>,
    config: Mutex<Option<NativeConfig>>,
    thermal: AtomicBool,
    tasks: Mutex<HashMap<String, Arc<TaskHandle>>>,
    lifecycle: tokio::sync::Mutex<()>,
    events: mpsc::UnboundedSender<NativeEvent>,
    stats: Mutex<HashMap<String, TaskStats>>,
}

impl EngineShared {
    /// Current client, or the configuration error that keeps traffic from bypassing a bad proxy setting.
    pub fn client(&self) -> Result<Client, EngineError> {
        self.client.read().unwrap().clone()
    }

    pub fn thermal(&self) -> bool {
        self.thermal.load(Ordering::Relaxed)
    }

    pub fn emit(&self, event: NativeEvent) {
        let _ = self.events.send(event);
    }

    /// Registers a loaded task and runs `run` to completion on the engine runtime. The registry entry is
    /// removed before the terminal event is emitted, so a follow-up `start` sees a clean slate.
    pub fn launch<F>(
        self: &Arc<Self>,
        id: String,
        control: Arc<TaskControl>,
        telemetry: Arc<dyn Telemetry>,
        request: Arc<RwLock<RequestCtx>>,
        initial_bytes: u64,
        run: F,
    ) where
        F: Future<Output = Outcome> + Send + 'static,
    {
        let (done_tx, done_rx) = watch::channel(false);
        let handle = Arc::new(TaskHandle {
            id: id.clone(),
            control,
            request,
            telemetry: OnceLock::new(),
            speed: Mutex::new(SpeedMeter::new(initial_bytes)),
            done: done_rx,
        });
        let _ = handle.telemetry.set(telemetry);
        self.tasks
            .lock()
            .unwrap()
            .insert(id.clone(), handle.clone());
        let shared = self.clone();
        self.handle.spawn(async move {
            let outcome = run.await;
            {
                let mut tasks = shared.tasks.lock().unwrap();
                if tasks.get(&id).is_some_and(|h| Arc::ptr_eq(h, &handle)) {
                    tasks.remove(&id);
                }
            }
            match outcome {
                Outcome::Completed {
                    artifacts,
                    total,
                    sha256,
                    container,
                } => shared.emit(NativeEvent::Completed {
                    task_id: id.clone(),
                    artifacts,
                    total_bytes: total as i64,
                    sha256,
                    container,
                }),
                Outcome::Failed(e) => shared.emit(NativeEvent::Failed {
                    task_id: id.clone(),
                    code: e.code,
                    message: e.message,
                }),
                Outcome::NeedsRefresh(status) => shared.emit(NativeEvent::NeedsRefresh {
                    task_id: id.clone(),
                    http_status: status as i32,
                }),
                Outcome::Stopped => {}
            }
            let _ = done_tx.send(true);
        });
    }

    pub fn fail_before_launch(&self, id: &str, e: EngineError) {
        self.emit(NativeEvent::Failed {
            task_id: id.to_string(),
            code: e.code,
            message: e.message,
        });
    }

    pub fn running(&self, id: &str) -> Option<Arc<TaskHandle>> {
        self.tasks.lock().unwrap().get(id).cloned()
    }

    /// Replaces the request a loaded task uses for its next connections.
    pub fn swap_request(&self, id: &str, request: RequestCtx) {
        if let Some(task) = self.running(id) {
            *task.request.write().unwrap() = request;
        }
    }

    pub fn record_stats(&self, id: &str, stats: TaskStats) {
        self.stats.lock().unwrap().insert(id.to_string(), stats);
    }
}

pub struct Engine {
    rt: Option<Runtime>,
    shared: Arc<EngineShared>,
    events_rx: tokio::sync::Mutex<mpsc::UnboundedReceiver<NativeEvent>>,
}

impl Drop for Engine {
    fn drop(&mut self) {
        if let Some(rt) = self.rt.take() {
            rt.shutdown_background();
        }
    }
}

impl Engine {
    pub fn new(tuning: Tuning) -> Self {
        let workers = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(2)
            .clamp(2, 4);
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(workers)
            .max_blocking_threads(64)
            .thread_name("shunt-http")
            .enable_all()
            .build()
            .expect("tokio runtime");
        let (events, events_rx) = mpsc::unbounded_channel();
        let shared = Arc::new(EngineShared {
            handle: rt.handle().clone(),
            tuning,
            limiter: RateLimiter::new(),
            client: RwLock::new(crate::net::build_client("", "")),
            config: Mutex::new(None),
            thermal: AtomicBool::new(false),
            tasks: Mutex::new(HashMap::new()),
            lifecycle: tokio::sync::Mutex::new(()),
            events,
            stats: Mutex::new(HashMap::new()),
        });
        Self {
            rt: Some(rt),
            shared,
            events_rx: tokio::sync::Mutex::new(events_rx),
        }
    }

    pub fn shared(&self) -> &Arc<EngineShared> {
        &self.shared
    }

    /// Runs `fut` on the engine runtime so callers on any executor never block it.
    async fn on_runtime<T, F>(&self, fut: F) -> Result<T, EngineError>
    where
        T: Send + 'static,
        F: Future<Output = Result<T, EngineError>> + Send + 'static,
    {
        match self.shared.handle.spawn(fut).await {
            Ok(r) => r,
            Err(e) if e.is_cancelled() => Err(EngineError::new(
                NativeErrorCode::Cancelled,
                "engine shut down",
            )),
            Err(e) => Err(EngineError::unknown(format!("engine task panicked: {e}"))),
        }
    }

    pub async fn probe(&self, request: NativeRequest) -> Result<NativeProbeResult, EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            let req = RequestCtx::from_native(&request)?;
            probe::probe(&shared, req).await
        })
        .await
    }

    pub async fn start(&self, spec: NativeTaskSpec) -> Result<(), EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            let _guard = shared.lifecycle.lock().await;
            if let Some(existing) = shared.running(&spec.task_id) {
                if !existing.control.is_stopping() {
                    return Ok(());
                }
                existing.wait_done().await;
            }
            match spec.kind {
                NativeTaskKind::Http => http_task::launch(&shared, spec).await,
                NativeTaskKind::Hls | NativeTaskKind::Dash => {
                    stream_task::launch(&shared, spec).await
                }
            }
            Ok(())
        })
        .await
    }

    pub async fn pause(&self, task_id: String) -> Result<(), EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            if let Some(task) = shared.running(&task_id) {
                task.control.stop(StopReason::Pause);
                task.wait_done().await;
            }
            Ok(())
        })
        .await
    }

    pub async fn remove(
        &self,
        spec: NativeTaskSpec,
        delete_files: bool,
    ) -> Result<(), EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            let _guard = shared.lifecycle.lock().await;
            if let Some(task) = shared.running(&spec.task_id) {
                task.control.stop(StopReason::Removed);
                task.wait_done().await;
            }
            tokio::task::spawn_blocking(move || {
                let sidecar = disk::sidecar_path(&spec.state_dir, &spec.task_id);
                disk::remove_if_exists(&disk::part_path(&spec.output_path))?;
                disk::remove_if_exists(&disk::audio_part_path(&spec.output_path))?;
                disk::remove_if_exists(&sidecar)?;
                disk::remove_if_exists(&sidecar.with_extension("tmp"))?;
                if delete_files {
                    disk::remove_if_exists(std::path::Path::new(&spec.output_path))?;
                }
                Ok(())
            })
            .await
            .map_err(|e| EngineError::unknown(format!("remove failed: {e}")))?
        })
        .await
    }

    pub async fn update_request(
        &self,
        spec: NativeTaskSpec,
        request: NativeRequest,
    ) -> Result<NativeRefreshOutcome, EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            let _guard = shared.lifecycle.lock().await;
            let req = RequestCtx::from_native(&request)?;
            match spec.kind {
                NativeTaskKind::Http => http_task::update_request(&shared, &spec, req).await,
                NativeTaskKind::Hls | NativeTaskKind::Dash => {
                    stream_task::update_request(&shared, &spec, req).await
                }
            }
        })
        .await
    }

    pub fn snapshots(&self) -> Vec<NativeSnapshot> {
        let handles: Vec<Arc<TaskHandle>> = self
            .shared
            .tasks
            .lock()
            .unwrap()
            .values()
            .cloned()
            .collect();
        handles.iter().filter_map(|h| h.snapshot()).collect()
    }

    pub async fn next_event(&self) -> Option<NativeEvent> {
        self.events_rx.lock().await.recv().await
    }

    pub fn configure(&self, config: NativeConfig) {
        let shared = &self.shared;
        let mut current = shared.config.lock().unwrap();
        let rebuild = match current.as_ref() {
            None => true,
            Some(c) => c.user_agent != config.user_agent || c.proxy != config.proxy,
        };
        if rebuild {
            *shared.client.write().unwrap() =
                crate::net::build_client(&config.user_agent, &config.proxy);
        }
        let bps = config.max_download_bps.max(0) as u64;
        if bps != shared.limiter.rate() {
            shared.limiter.set_rate(bps);
        }
        shared
            .thermal
            .store(config.thermal_throttle, Ordering::Relaxed);
        *current = Some(config);
    }

    pub async fn flush(&self) -> Result<(), EngineError> {
        let shared = self.shared.clone();
        self.on_runtime(async move {
            let handles: Vec<Arc<TaskHandle>> =
                shared.tasks.lock().unwrap().values().cloned().collect();
            let mut acks = Vec::new();
            for h in &handles {
                let (tx, rx) = oneshot::channel();
                if h.control.flush_tx.send(tx).is_ok() {
                    acks.push(rx);
                }
            }
            let deadline = tokio::time::Instant::now() + Duration::from_millis(2500);
            for rx in acks {
                let _ = tokio::time::timeout_at(deadline, rx).await;
            }
            Ok(())
        })
        .await
    }

    /// Counters of the last finished run of a task (diagnostics and tests).
    pub fn stats(&self, task_id: &str) -> Option<TaskStats> {
        self.shared.stats.lock().unwrap().get(task_id).cloned()
    }

    /// Test hook: true while a task with this id is loaded.
    pub fn is_loaded(&self, task_id: &str) -> bool {
        self.shared.running(task_id).is_some()
    }
}
