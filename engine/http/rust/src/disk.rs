//! File-system primitives: positional writes, preallocation, durable sidecar writes, hashing.
//! Everything here blocks and must run on the blocking pool.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

use crate::error::EngineError;

pub fn part_path(output: &str) -> PathBuf {
    PathBuf::from(format!("{output}.shunt.part"))
}

pub fn audio_part_path(output: &str) -> PathBuf {
    PathBuf::from(format!("{output}.shunt.part.audio"))
}

/// One sidecar per task inside `state_dir`; the task id is made path-safe.
pub fn sidecar_path(state_dir: &str, task_id: &str) -> PathBuf {
    let safe: String = task_id
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.' {
                c
            } else {
                '_'
            }
        })
        .collect();
    Path::new(state_dir).join(format!("{safe}.shunt-state.json"))
}

pub fn ensure_parent(path: &Path) -> Result<(), EngineError> {
    if let Some(parent) = path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent).map_err(|e| EngineError::io("cannot create directory", &e))?;
    }
    Ok(())
}

/// Opens (creating if needed) a data file for positional writes. `truncate` restarts it from zero.
pub fn open_data_file(path: &Path, truncate: bool) -> Result<File, EngineError> {
    ensure_parent(path)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(path)
        .map_err(|e| EngineError::io("cannot open download file", &e))?;
    if truncate {
        file.set_len(0)
            .map_err(|e| EngineError::io("cannot truncate download file", &e))?;
    }
    Ok(file)
}

/// Best-effort allocation of `len` bytes so a full disk is detected up front. File systems without
/// `fallocate` (FUSE, exFAT, sdcardfs) are tolerated; an explicit ENOSPC is not.
pub fn preallocate(file: &File, len: u64) -> Result<(), EngineError> {
    if len == 0 {
        return Ok(());
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::fd::AsRawFd;
        let rc = unsafe { libc::fallocate(file.as_raw_fd(), 0, 0, len as libc::off_t) };
        if rc != 0 {
            let err = io::Error::last_os_error();
            return match err.raw_os_error() {
                Some(libc::ENOSPC) | Some(libc::EDQUOT) | Some(libc::EFBIG) => {
                    Err(EngineError::io("not enough free space", &err))
                }
                _ => Ok(()),
            };
        }
        Ok(())
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        let _ = (file, len);
        Ok(())
    }
}

pub fn write_at(file: &File, buf: &[u8], offset: u64) -> Result<(), EngineError> {
    file.write_all_at(buf, offset)
        .map_err(|e| EngineError::io("write failed", &e))
}

pub fn read_at(file: &File, buf: &mut [u8], offset: u64) -> Result<(), EngineError> {
    file.read_exact_at(buf, offset)
        .map_err(|e| EngineError::io("read failed", &e))
}

pub fn sync_data(file: &File) -> Result<(), EngineError> {
    file.sync_data()
        .map_err(|e| EngineError::io("fdatasync failed", &e))
}

/// Writes `bytes` to `path` atomically and durably: tmp file → fsync → rename → fsync directory.
pub fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), EngineError> {
    ensure_parent(path)?;
    let tmp = path.with_extension("tmp");
    {
        let mut f =
            File::create(&tmp).map_err(|e| EngineError::io("cannot write state file", &e))?;
        f.write_all(bytes)
            .map_err(|e| EngineError::io("cannot write state file", &e))?;
        f.sync_all()
            .map_err(|e| EngineError::io("cannot sync state file", &e))?;
    }
    fs::rename(&tmp, path).map_err(|e| EngineError::io("cannot commit state file", &e))?;
    sync_dir(path);
    Ok(())
}

/// fsync of the containing directory so a rename survives power loss; failures are ignored because
/// several Android file systems refuse directory fsync.
pub fn sync_dir(path: &Path) {
    if let Some(parent) = path.parent()
        && let Ok(dir) = File::open(parent)
    {
        let _ = dir.sync_all();
    }
}

pub fn remove_if_exists(path: &Path) -> Result<(), EngineError> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(EngineError::io("cannot delete file", &e)),
    }
}

/// Streams the file through SHA-256 and returns lowercase hex.
pub fn sha256_file(path: &Path) -> Result<String, EngineError> {
    let mut f =
        File::open(path).map_err(|e| EngineError::io("cannot open file for hashing", &e))?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 1 << 20];
    loop {
        let n = f
            .read(&mut buf)
            .map_err(|e| EngineError::io("cannot read file for hashing", &e))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(to_hex(&hasher.finalize()))
}

pub fn to_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 15) as usize] as char);
    }
    s
}

pub fn file_len(path: &Path) -> Option<u64> {
    fs::metadata(path).ok().map(|m| m.len())
}
