//! In-process HTTP/1.1 test server with Range / If-Range support and fault injection, plus helpers.
#![allow(dead_code)]

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use sha2::{Digest, Sha256};
use shunt_http::{
    NativeEvent, NativeHttpEngine, NativeRequest, NativeTaskKind, NativeTaskSpec, Tuning,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

#[derive(Clone)]
pub struct FileEntry {
    pub data: Arc<Vec<u8>>,
    pub etag: Option<String>,
    pub last_modified: Option<String>,
    pub content_type: String,
    pub content_disposition: Option<String>,
}

impl FileEntry {
    pub fn new(data: Vec<u8>) -> Self {
        Self {
            data: Arc::new(data),
            etag: Some("\"v1\"".into()),
            last_modified: Some("Wed, 01 Jan 2025 00:00:00 GMT".into()),
            content_type: "application/octet-stream".into(),
            content_disposition: None,
        }
    }

    pub fn typed(data: Vec<u8>, content_type: &str) -> Self {
        Self {
            content_type: content_type.into(),
            etag: None,
            last_modified: None,
            ..Self::new(data)
        }
    }
}

#[derive(Debug, Clone)]
pub struct Req {
    pub path: String,
    pub query: HashMap<String, String>,
    pub headers: HashMap<String, String>,
    pub range: Option<(u64, Option<u64>)>,
}

pub enum Decision {
    /// Serve the file, optionally throttled to bytes/s.
    Serve {
        rate: Option<u64>,
    },
    Status(u16),
    Redirect(String),
    /// 200 without Content-Length whose body never ends (until the client hangs up).
    Endless,
}

pub type Policy = Arc<dyn Fn(&Req, &ServerState) -> Decision + Send + Sync>;

pub struct ServerState {
    pub files: Mutex<HashMap<String, FileEntry>>,
    pub policy: Mutex<Option<Policy>>,
    pub ignore_range: std::sync::atomic::AtomicBool,
    pub max_concurrent: AtomicUsize,
    pub active: AtomicUsize,
    pub peak: AtomicUsize,
    pub bytes_served: AtomicU64,
    pub requests: Mutex<Vec<Req>>,
    /// Bumping this aborts every response that is currently streaming.
    pub abort_epoch: AtomicU64,
}

pub struct Server {
    pub addr: SocketAddr,
    pub state: Arc<ServerState>,
}

impl Server {
    pub async fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let state = Arc::new(ServerState {
            files: Mutex::new(HashMap::new()),
            policy: Mutex::new(None),
            ignore_range: Default::default(),
            max_concurrent: AtomicUsize::new(usize::MAX),
            active: AtomicUsize::new(0),
            peak: AtomicUsize::new(0),
            bytes_served: AtomicU64::new(0),
            requests: Mutex::new(Vec::new()),
            abort_epoch: AtomicU64::new(0),
        });
        let st = state.clone();
        tokio::spawn(async move {
            loop {
                let Ok((sock, _)) = listener.accept().await else {
                    return;
                };
                let st = st.clone();
                tokio::spawn(async move {
                    let _ = handle(sock, st).await;
                });
            }
        });
        Self { addr, state }
    }

    pub fn url(&self, path: &str) -> String {
        format!("http://{}{}", self.addr, path)
    }

    pub fn put(&self, path: &str, entry: FileEntry) {
        self.state
            .files
            .lock()
            .unwrap()
            .insert(path.to_string(), entry);
    }

    pub fn policy(&self, p: impl Fn(&Req, &ServerState) -> Decision + Send + Sync + 'static) {
        *self.state.policy.lock().unwrap() = Some(Arc::new(p));
    }

    pub fn abort_all(&self) {
        self.state.abort_epoch.fetch_add(1, Ordering::SeqCst);
    }

    pub fn served(&self) -> u64 {
        self.state.bytes_served.load(Ordering::SeqCst)
    }
}

struct ActiveGuard(Arc<ServerState>);

impl Drop for ActiveGuard {
    fn drop(&mut self) {
        self.0.active.fetch_sub(1, Ordering::SeqCst);
    }
}

fn parse_range(v: &str) -> Option<(u64, Option<u64>)> {
    let r = v.trim().strip_prefix("bytes=")?;
    let (a, b) = r.split_once('-')?;
    let a = a.trim().parse().ok()?;
    let b = if b.trim().is_empty() {
        None
    } else {
        Some(b.trim().parse().ok()?)
    };
    Some((a, b))
}

async fn handle(mut sock: TcpStream, st: Arc<ServerState>) -> std::io::Result<()> {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    loop {
        let n = sock.read(&mut tmp).await?;
        if n == 0 {
            return Ok(());
        }
        buf.extend_from_slice(&tmp[..n]);
        if buf.windows(4).any(|w| w == b"\r\n\r\n") || buf.len() > 64 * 1024 {
            break;
        }
    }
    let text = String::from_utf8_lossy(&buf).to_string();
    let mut lines = text.split("\r\n");
    let request_line = lines.next().unwrap_or("");
    let target = request_line
        .split_whitespace()
        .nth(1)
        .unwrap_or("/")
        .to_string();
    let (path, query_str) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (target.clone(), String::new()),
    };
    let query = query_str
        .split('&')
        .filter_map(|kv| {
            kv.split_once('=')
                .map(|(k, v)| (k.to_string(), v.to_string()))
        })
        .collect();
    let mut headers = HashMap::new();
    for line in lines {
        if line.is_empty() {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let range = headers.get("range").and_then(|r| parse_range(r));
    let req = Req {
        path: path.clone(),
        query,
        headers,
        range,
    };
    st.requests.lock().unwrap().push(req.clone());

    let n = st.active.fetch_add(1, Ordering::SeqCst) + 1;
    let _guard = ActiveGuard(st.clone());
    if n > st.max_concurrent.load(Ordering::SeqCst) {
        return respond_status(&mut sock, 503).await;
    }
    st.peak.fetch_max(n, Ordering::SeqCst);

    let policy = st.policy.lock().unwrap().clone();
    let decision = policy
        .map(|p| p(&req, &st))
        .unwrap_or(Decision::Serve { rate: None });
    let rate = match decision {
        Decision::Status(code) => return respond_status(&mut sock, code).await,
        Decision::Redirect(to) => {
            let resp = format!(
                "HTTP/1.1 302 Found\r\nLocation: {to}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            );
            return sock.write_all(resp.as_bytes()).await;
        }
        Decision::Endless => return respond_endless(&mut sock, &st).await,
        Decision::Serve { rate } => rate,
    };
    let Some(file) = st.files.lock().unwrap().get(&path).cloned() else {
        return respond_status(&mut sock, 404).await;
    };
    let len = file.data.len() as u64;
    let mut use_range = req
        .range
        .filter(|_| !st.ignore_range.load(Ordering::SeqCst));
    if let Some(ir) = req.headers.get("if-range") {
        let matches = file.etag.as_deref() == Some(ir.as_str())
            || file.last_modified.as_deref() == Some(ir.as_str());
        if !matches {
            use_range = None;
        }
    }
    let mut head = String::new();
    let (status, start, end) = match use_range {
        Some((a, _)) if a >= len => {
            let resp = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{len}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            );
            return sock.write_all(resp.as_bytes()).await;
        }
        Some((a, b)) => {
            let e = b.map(|b| b.min(len - 1)).unwrap_or(len - 1);
            head.push_str(&format!("Content-Range: bytes {a}-{e}/{len}\r\n"));
            ("206 Partial Content", a, e + 1)
        }
        None => ("200 OK", 0, len),
    };
    head.push_str(&format!(
        "Content-Length: {}\r\nAccept-Ranges: bytes\r\nContent-Type: {}\r\n",
        end - start,
        file.content_type
    ));
    if let Some(e) = &file.etag {
        head.push_str(&format!("ETag: {e}\r\n"));
    }
    if let Some(l) = &file.last_modified {
        head.push_str(&format!("Last-Modified: {l}\r\n"));
    }
    if let Some(cd) = &file.content_disposition {
        head.push_str(&format!("Content-Disposition: {cd}\r\n"));
    }
    sock.write_all(format!("HTTP/1.1 {status}\r\n{head}Connection: close\r\n\r\n").as_bytes())
        .await?;
    let epoch = st.abort_epoch.load(Ordering::SeqCst);
    let chunk = 16 * 1024u64;
    let began = Instant::now();
    let mut sent = 0u64;
    let mut off = start;
    while off < end {
        if st.abort_epoch.load(Ordering::SeqCst) != epoch {
            return Ok(());
        }
        let n = chunk.min(end - off);
        sock.write_all(&file.data[off as usize..(off + n) as usize])
            .await?;
        st.bytes_served.fetch_add(n, Ordering::SeqCst);
        off += n;
        sent += n;
        if let Some(rate) = rate {
            let due = Duration::from_secs_f64(sent as f64 / rate as f64);
            let elapsed = began.elapsed();
            if due > elapsed {
                tokio::time::sleep(due - elapsed).await;
            }
        }
    }
    sock.flush().await
}

async fn respond_endless(sock: &mut TcpStream, st: &ServerState) -> std::io::Result<()> {
    sock.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n")
        .await?;
    let chunk = vec![0x47u8; 64 * 1024];
    let epoch = st.abort_epoch.load(Ordering::SeqCst);
    while st.abort_epoch.load(Ordering::SeqCst) == epoch {
        sock.write_all(&chunk).await?;
        st.bytes_served
            .fetch_add(chunk.len() as u64, Ordering::SeqCst);
    }
    Ok(())
}

async fn respond_status(sock: &mut TcpStream, code: u16) -> std::io::Result<()> {
    let resp = format!("HTTP/1.1 {code} Status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    sock.write_all(resp.as_bytes()).await
}

/// Deterministic pseudo-random bytes.
pub fn data(len: usize, seed: u64) -> Vec<u8> {
    let mut x = seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1;
    let mut out = Vec::with_capacity(len);
    while out.len() < len {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        out.extend_from_slice(&x.to_le_bytes());
    }
    out.truncate(len);
    out
}

pub fn sha256_hex(data: &[u8]) -> String {
    Sha256::digest(data)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

pub fn scratch(name: &str) -> PathBuf {
    let dir =
        PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(format!("{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

pub fn fast_tuning() -> Tuning {
    Tuning {
        backoff_base: Duration::from_millis(100),
        backoff_max: Duration::from_secs(1),
        checkpoint_interval: Duration::from_millis(500),
        recover_after: Duration::from_secs(30),
        ..Tuning::default()
    }
}

pub fn request(url: String) -> NativeRequest {
    NativeRequest {
        url,
        headers: HashMap::new(),
    }
}

pub fn request_with(url: String, headers: &[(&str, &str)]) -> NativeRequest {
    NativeRequest {
        url,
        headers: headers
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect(),
    }
}

/// Requests the server saw, in order.
pub fn seen(server: &Server) -> Vec<Req> {
    server.state.requests.lock().unwrap().clone()
}

pub fn spec(
    id: &str,
    kind: NativeTaskKind,
    url: String,
    dir: &std::path::Path,
    connections: i32,
) -> NativeTaskSpec {
    NativeTaskSpec {
        task_id: id.into(),
        kind,
        request: request(url),
        output_path: dir.join(format!("{id}.out")).to_string_lossy().into_owned(),
        state_dir: dir.join("state").to_string_lossy().into_owned(),
        total_bytes: -1,
        resumable: true,
        etag: None,
        last_modified: None,
        connections,
        variant_id: None,
    }
}

/// Next terminal event (Completed / Failed / NeedsRefresh) for `id`, skipping metadata updates.
pub async fn terminal(engine: &NativeHttpEngine, id: &str, timeout: Duration) -> NativeEvent {
    let deadline = Instant::now() + timeout;
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        let ev = tokio::time::timeout(left, engine.next_event())
            .await
            .unwrap_or_else(|_| panic!("no terminal event for {id} within {timeout:?}"))
            .expect("event stream closed");
        if ev.task_id() != id {
            continue;
        }
        if !matches!(ev, NativeEvent::MetadataChanged { .. }) {
            return ev;
        }
    }
}

/// Polls snapshots until `pred` holds for the task.
pub async fn wait_progress(
    engine: &NativeHttpEngine,
    id: &str,
    timeout: Duration,
    pred: impl Fn(&shunt_http::NativeSnapshot) -> bool,
) {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if engine
            .snapshots()
            .iter()
            .any(|s| s.task_id == id && pred(s))
        {
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("progress condition not reached for {id}");
}
