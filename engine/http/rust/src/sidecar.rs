//! Versioned resume state stored next to each task in its state directory.

use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::disk;
use crate::error::EngineError;
use crate::net::Validators;

pub const VERSION: u32 = 1;

/// End marker for a segment whose length is not known yet.
pub const OPEN_END: u64 = u64::MAX;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Sidecar {
    Http(HttpState),
    Stream(StreamState),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HttpState {
    pub version: u32,
    /// -1 when unknown.
    pub total: i64,
    pub resumable: bool,
    pub validators: Validators,
    /// `[start, end_exclusive, durable_end]`; `end_exclusive == OPEN_END` while the length is unknown.
    pub segments: Vec<[u64; 3]>,
    /// Every byte is durable in the `.part` file; only the rename may be missing.
    pub complete: bool,
}

impl HttpState {
    pub fn durable_bytes(&self) -> u64 {
        self.segments
            .iter()
            .map(|s| s[2].saturating_sub(s[0]))
            .sum()
    }

    /// Any fully durable 64 KiB-capable range, used to sample-compare a refreshed link.
    pub fn completed_range(&self, len: u64) -> Option<(u64, u64)> {
        self.segments.iter().find_map(|s| {
            let have = s[2].saturating_sub(s[0]);
            (have > 0).then(|| (s[0], have.min(len)))
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StreamState {
    pub version: u32,
    pub variant_id: Option<String>,
    /// Hash of the segment layout (count, durations, byte ranges) of every track.
    pub signature: u64,
    pub container: String,
    pub tracks: Vec<TrackProgress>,
    pub complete: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrackProgress {
    pub segments: usize,
    pub written_segments: usize,
    pub written_bytes: u64,
    /// Index of the init section most recently written into the artifact.
    pub last_init: Option<usize>,
}

pub fn load(path: &Path) -> Option<Sidecar> {
    let bytes = std::fs::read(path).ok()?;
    let sidecar: Sidecar = serde_json::from_slice(&bytes).ok()?;
    let version = match &sidecar {
        Sidecar::Http(h) => h.version,
        Sidecar::Stream(s) => s.version,
    };
    (version == VERSION).then_some(sidecar)
}

pub fn store(path: &Path, sidecar: &Sidecar) -> Result<(), EngineError> {
    let bytes = serde_json::to_vec(sidecar)
        .map_err(|e| EngineError::unknown(format!("state encode: {e}")))?;
    disk::write_atomic(path, &bytes)
}
