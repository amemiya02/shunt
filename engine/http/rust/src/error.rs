use std::fmt;
use std::io;

/// Mirrors `app.shunt.model.ErrorCode`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum NativeErrorCode {
    Network,
    HttpStatus,
    LinkExpired,
    DiskFull,
    Io,
    FileChanged,
    Unsupported,
    Cancelled,
    ChecksumMismatch,
    Permission,
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EngineError {
    pub code: NativeErrorCode,
    pub message: String,
}

impl EngineError {
    pub fn new(code: NativeErrorCode, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }

    pub fn network(message: impl Into<String>) -> Self {
        Self::new(NativeErrorCode::Network, message)
    }

    pub fn unsupported(message: impl Into<String>) -> Self {
        Self::new(NativeErrorCode::Unsupported, message)
    }

    pub fn file_changed(message: impl Into<String>) -> Self {
        Self::new(NativeErrorCode::FileChanged, message)
    }

    pub fn http_status(status: u16) -> Self {
        Self::new(NativeErrorCode::HttpStatus, format!("HTTP {status}"))
    }

    pub fn unknown(message: impl Into<String>) -> Self {
        Self::new(NativeErrorCode::Unknown, message)
    }

    /// Maps an I/O error from the data or state files, recognising full disks and permission problems.
    pub fn io(context: &str, err: &io::Error) -> Self {
        let code = match err.raw_os_error() {
            Some(libc::ENOSPC) | Some(libc::EDQUOT) | Some(libc::EFBIG) => {
                NativeErrorCode::DiskFull
            }
            Some(libc::EACCES) | Some(libc::EPERM) | Some(libc::EROFS) => {
                NativeErrorCode::Permission
            }
            _ => match err.kind() {
                io::ErrorKind::StorageFull
                | io::ErrorKind::QuotaExceeded
                | io::ErrorKind::FileTooLarge => NativeErrorCode::DiskFull,
                io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                    NativeErrorCode::Permission
                }
                _ => NativeErrorCode::Io,
            },
        };
        Self::new(code, format!("{context}: {err}"))
    }
}

impl fmt::Display for EngineError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:?}: {}", self.code, self.message)
    }
}

impl std::error::Error for EngineError {}

/// Error type crossing the FFI boundary; Kotlin sees `NativeException.Failure(code, detail)`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum NativeError {
    Failure {
        code: NativeErrorCode,
        detail: String,
    },
}

impl fmt::Display for NativeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            NativeError::Failure { code, detail } => write!(f, "{code:?}: {detail}"),
        }
    }
}

impl std::error::Error for NativeError {}

impl From<EngineError> for NativeError {
    fn from(e: EngineError) -> Self {
        NativeError::Failure {
            code: e.code,
            detail: e.message,
        }
    }
}
