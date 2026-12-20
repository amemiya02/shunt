//! Shunt HTTP / HLS / DASH transfer engine, exported to Kotlin through UniFFI.
//!
//! The FFI surface lives in this file; everything else is plain Rust so the engine can be
//! exercised directly by `cargo test`.

uniffi::setup_scaffolding!();

pub mod dash;
pub mod disk;
pub mod engine;
pub mod error;
pub mod hls;
pub mod http_task;
pub mod names;
pub mod net;
pub mod probe;
pub mod ratelimit;
pub mod retry;
pub mod sidecar;
pub mod stream;
pub mod stream_task;
pub mod telemetry;

use std::collections::HashMap;
use std::sync::Arc;

pub use engine::Tuning;
pub use error::{EngineError, NativeError, NativeErrorCode};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeRequest {
    pub url: String,
    pub headers: HashMap<String, String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum NativeTaskKind {
    Http,
    Hls,
    Dash,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeVariant {
    pub id: String,
    pub label: String,
    pub bandwidth: i64,
    pub width: i32,
    pub height: i32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct NativeProbeResult {
    pub kind: NativeTaskKind,
    pub request: NativeRequest,
    pub file_name: String,
    pub total_bytes: i64,
    pub resumable: bool,
    pub mime_type: Option<String>,
    pub etag: Option<String>,
    pub last_modified: Option<String>,
    pub variants: Vec<NativeVariant>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeTaskSpec {
    pub task_id: String,
    pub kind: NativeTaskKind,
    pub request: NativeRequest,
    pub output_path: String,
    pub state_dir: String,
    pub total_bytes: i64,
    pub resumable: bool,
    pub etag: Option<String>,
    pub last_modified: Option<String>,
    pub connections: i32,
    pub variant_id: Option<String>,
}

/// One HTTP segment; `end` is inclusive.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeSegment {
    pub start: i64,
    pub end: i64,
    pub downloaded: i64,
    pub active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeSnapshot {
    pub task_id: String,
    pub downloaded_bytes: i64,
    pub total_bytes: i64,
    pub speed_bps: i64,
    pub eta_seconds: i64,
    pub connections: i32,
    pub segments: Vec<NativeSegment>,
    /// HLS/DASH: one byte per media segment, 1 = downloaded.
    pub pieces: Option<Vec<u8>>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum NativeEvent {
    Completed {
        task_id: String,
        artifacts: Vec<String>,
        total_bytes: i64,
        sha256: Option<String>,
        container: String,
    },
    Failed {
        task_id: String,
        code: NativeErrorCode,
        message: String,
    },
    NeedsRefresh {
        task_id: String,
        http_status: i32,
    },
    MetadataChanged {
        task_id: String,
        total_bytes: i64,
        file_name: Option<String>,
    },
}

impl NativeEvent {
    pub fn task_id(&self) -> &str {
        match self {
            NativeEvent::Completed { task_id, .. }
            | NativeEvent::Failed { task_id, .. }
            | NativeEvent::NeedsRefresh { task_id, .. }
            | NativeEvent::MetadataChanged { task_id, .. } => task_id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum NativeRefreshOutcome {
    Accepted,
    Mismatch { reason: String },
}

#[derive(Debug, Clone, PartialEq, Eq, Default, uniffi::Record)]
pub struct NativeConfig {
    pub max_download_bps: i64,
    pub user_agent: String,
    pub proxy: String,
    pub thermal_throttle: bool,
}

/// The engine object handed to Kotlin. Owns a private Tokio runtime; dropping it aborts every transfer
/// without checkpointing (which is exactly what process death looks like to the resume logic).
#[derive(uniffi::Object)]
pub struct NativeHttpEngine {
    engine: engine::Engine,
}

#[uniffi::export]
impl NativeHttpEngine {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            engine: engine::Engine::new(Tuning::default()),
        })
    }

    pub async fn probe(&self, request: NativeRequest) -> Result<NativeProbeResult, NativeError> {
        Ok(self.engine.probe(request).await?)
    }

    pub async fn start(&self, spec: NativeTaskSpec) -> Result<(), NativeError> {
        Ok(self.engine.start(spec).await?)
    }

    pub async fn pause(&self, task_id: String) -> Result<(), NativeError> {
        Ok(self.engine.pause(task_id).await?)
    }

    pub async fn remove(
        &self,
        spec: NativeTaskSpec,
        delete_files: bool,
    ) -> Result<(), NativeError> {
        Ok(self.engine.remove(spec, delete_files).await?)
    }

    pub async fn update_request(
        &self,
        spec: NativeTaskSpec,
        request: NativeRequest,
    ) -> Result<NativeRefreshOutcome, NativeError> {
        Ok(self.engine.update_request(spec, request).await?)
    }

    pub fn snapshots(&self) -> Vec<NativeSnapshot> {
        self.engine.snapshots()
    }

    /// Next engine event; resolves when one is available. Events are delivered exactly once.
    pub async fn next_event(&self) -> Option<NativeEvent> {
        self.engine.next_event().await
    }

    pub fn configure(&self, config: NativeConfig) {
        self.engine.configure(config)
    }

    pub async fn flush(&self) -> Result<(), NativeError> {
        Ok(self.engine.flush().await?)
    }
}

impl NativeHttpEngine {
    /// Rust-side constructor with non-default timing knobs (used by the test-suite).
    pub fn with_tuning(tuning: Tuning) -> Arc<Self> {
        Arc::new(Self {
            engine: engine::Engine::new(tuning),
        })
    }

    pub fn engine(&self) -> &engine::Engine {
        &self.engine
    }
}
