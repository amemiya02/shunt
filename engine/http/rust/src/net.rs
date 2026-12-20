//! HTTP client construction and request/response helpers shared by every transfer kind.

use std::sync::{Arc, OnceLock};
use std::time::Duration;

use reqwest::header::{self, HeaderMap, HeaderName, HeaderValue};
use reqwest::{Client, RequestBuilder, Response, StatusCode};
use url::Url;

use crate::NativeRequest;
use crate::error::{EngineError, NativeErrorCode};

pub const DEFAULT_USER_AGENT: &str = concat!("Shunt/", env!("CARGO_PKG_VERSION"));

/// Validated request: URL plus caller-supplied headers (Cookie, Referer, Authorization, …).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RequestCtx {
    pub url: Url,
    pub headers: Vec<(String, String)>,
}

impl RequestCtx {
    pub fn from_native(req: &NativeRequest) -> Result<Self, EngineError> {
        let url = Url::parse(req.url.trim())
            .map_err(|e| EngineError::unsupported(format!("invalid URL: {e}")))?;
        if url.scheme() != "http" && url.scheme() != "https" {
            return Err(EngineError::unsupported(format!(
                "unsupported scheme: {}",
                url.scheme()
            )));
        }
        let mut headers: Vec<(String, String)> = req
            .headers
            .iter()
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        headers.sort();
        Ok(Self { url, headers })
    }

    pub fn to_native(&self) -> NativeRequest {
        NativeRequest {
            url: self.url.to_string(),
            headers: self.headers.iter().cloned().collect(),
        }
    }

    /// Request for a resource this one refers to (variant playlist, segment, key). Credentials only go
    /// to the exact origin (scheme, host, port) the user supplied them for; Referer, User-Agent and the
    /// other headers go everywhere.
    pub fn for_url(&self, url: &Url) -> Self {
        let same_origin = url.origin() == self.url.origin();
        Self {
            url: url.clone(),
            headers: self
                .headers
                .iter()
                .filter(|(name, _)| same_origin || !is_credential(name))
                .cloned()
                .collect(),
        }
    }
}

/// The headers reqwest also drops when a redirect leaves the origin.
fn is_credential(name: &str) -> bool {
    ["cookie", "cookie2", "authorization", "proxy-authorization"]
        .iter()
        .any(|c| name.eq_ignore_ascii_case(c))
}

/// Builds a client: HTTP/1.1 only (one TCP connection per concurrent request), rustls with the platform
/// trust store, no transparent decompression, optional HTTP / SOCKS proxy.
///
/// Every connection starts from the URL the user supplied and lets reqwest follow redirects, which drops
/// Cookie / Authorization / Proxy-Authorization whenever a hop changes scheme, host or port (reqwest
/// 0.13 compares all three, so an https → http downgrade on the same host:port is covered too).
/// Automatic Referer is off: it would replace the caller's Referer with the redirecting URL and hand that
/// URL, query tokens included, to the next host.
pub fn build_client(user_agent: &str, proxy: &str) -> Result<Client, EngineError> {
    let ua = if user_agent.trim().is_empty() {
        DEFAULT_USER_AGENT
    } else {
        user_agent.trim()
    };
    let mut builder = Client::builder()
        .tls_backend_preconfigured(tls_config().as_ref().clone())
        .http1_only()
        .user_agent(ua)
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(30))
        .pool_idle_timeout(Duration::from_secs(20))
        .pool_max_idle_per_host(16)
        .tcp_nodelay(true)
        .tcp_keepalive(Duration::from_secs(30))
        .redirect(reqwest::redirect::Policy::limited(10))
        .referer(false);
    let proxy = proxy.trim();
    builder = if proxy.is_empty() {
        builder.no_proxy()
    } else {
        let p = reqwest::Proxy::all(proxy)
            .map_err(|e| EngineError::unsupported(format!("invalid proxy \"{proxy}\": {e}")))?;
        builder.proxy(p)
    };
    builder
        .build()
        .map_err(|e| EngineError::unknown(format!("cannot build HTTP client: {e}")))
}

fn tls_config() -> Arc<rustls::ClientConfig> {
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG
        .get_or_init(|| {
            let mut roots = rustls::RootCertStore::empty();
            load_system_roots(&mut roots);
            if roots.is_empty() {
                for der in webpki_root_certs::TLS_SERVER_ROOT_CERTS {
                    let _ = roots.add(der.clone());
                }
            }
            // ring rather than aws-lc-rs: it cross-compiles for every Android ABI with just the NDK clang
            // (no cmake/perl), and a downloader gains little from post-quantum key exchange today.
            #[allow(deprecated)]
            let provider = Arc::new(rustls::crypto::ring::default_provider());
            let mut config = rustls::ClientConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .expect("ring supports the default protocol versions")
                .with_root_certificates(roots)
                .with_no_client_auth();
            config.alpn_protocols = vec![b"http/1.1".to_vec()];
            Arc::new(config)
        })
        .clone()
}

/// Android keeps its CA store as PEM files; the APEX copy (Android 14+) is the updatable one.
#[cfg(target_os = "android")]
fn load_system_roots(roots: &mut rustls::RootCertStore) {
    use rustls::pki_types::CertificateDer;
    use rustls::pki_types::pem::PemObject;
    for dir in [
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
    ] {
        let Ok(entries) = std::fs::read_dir(dir) else {
            continue;
        };
        for entry in entries.flatten() {
            if let Ok(bytes) = std::fs::read(entry.path()) {
                for cert in CertificateDer::pem_slice_iter(&bytes).flatten() {
                    let _ = roots.add(cert);
                }
            }
        }
        if !roots.is_empty() {
            return;
        }
    }
}

#[cfg(not(target_os = "android"))]
fn load_system_roots(_roots: &mut rustls::RootCertStore) {}

/// Builds a GET with the caller's headers, identity encoding, and optional `Range` / `If-Range`.
pub fn get(
    client: &Client,
    req: &RequestCtx,
    range: Option<(u64, Option<u64>)>,
    if_range: Option<&str>,
) -> RequestBuilder {
    let mut headers = HeaderMap::new();
    for (name, value) in &req.headers {
        let lower = name.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "range"
                | "if-range"
                | "accept-encoding"
                | "host"
                | "content-length"
                | "connection"
                | "transfer-encoding"
        ) {
            continue;
        }
        if let (Ok(n), Ok(v)) = (
            HeaderName::from_bytes(name.as_bytes()),
            HeaderValue::from_str(value),
        ) {
            headers.append(n, v);
        }
    }
    headers.insert(
        header::ACCEPT_ENCODING,
        HeaderValue::from_static("identity"),
    );
    if let Some((start, end)) = range {
        let value = match end {
            Some(end) => format!("bytes={start}-{end}"),
            None => format!("bytes={start}-"),
        };
        headers.insert(header::RANGE, HeaderValue::from_str(&value).expect("ascii"));
    }
    if let Some(v) = if_range
        && let Ok(v) = HeaderValue::from_str(v)
    {
        headers.insert(header::IF_RANGE, v);
    }
    client.get(req.url.clone()).headers(headers)
}

/// Why a request did not produce a usable response.
#[derive(Debug, Clone)]
pub enum Failure {
    /// 401 / 403 / 410: the link expired.
    Expired(u16),
    /// 429 / 503 or connection refused: lower concurrency and back off.
    Throttled {
        status: Option<u16>,
        retry_after: Option<Duration>,
    },
    /// Timeouts, resets, early EOF, 5xx: retry with backoff.
    Transient(String),
    /// Give up immediately.
    Fatal(EngineError),
}

impl Failure {
    pub fn describe(&self) -> String {
        match self {
            Failure::Expired(s) => format!("HTTP {s}"),
            Failure::Throttled {
                status: Some(s), ..
            } => format!("HTTP {s}"),
            Failure::Throttled { status: None, .. } => "connection refused".into(),
            Failure::Transient(m) => m.clone(),
            Failure::Fatal(e) => e.message.clone(),
        }
    }
}

pub fn classify_status(resp: &Response) -> Failure {
    let status = resp.status();
    let code = status.as_u16();
    match status {
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN | StatusCode::GONE => {
            Failure::Expired(code)
        }
        StatusCode::TOO_MANY_REQUESTS | StatusCode::SERVICE_UNAVAILABLE => Failure::Throttled {
            status: Some(code),
            retry_after: retry_after(resp.headers()),
        },
        StatusCode::RANGE_NOT_SATISFIABLE => Failure::Fatal(EngineError::file_changed(
            "server rejected the byte range (resource shrank)",
        )),
        StatusCode::REQUEST_TIMEOUT | StatusCode::TOO_EARLY => {
            Failure::Transient(format!("HTTP {code}"))
        }
        s if s.is_server_error() => Failure::Transient(format!("HTTP {code}")),
        _ => Failure::Fatal(EngineError::http_status(code)),
    }
}

pub fn classify_error(err: &reqwest::Error) -> Failure {
    if err.is_builder() {
        return Failure::Fatal(EngineError::unsupported(format!("bad request: {err}")));
    }
    if err.is_redirect() {
        return Failure::Fatal(EngineError::new(
            NativeErrorCode::HttpStatus,
            format!("redirect error: {err}"),
        ));
    }
    if is_connection_refused(err) {
        return Failure::Throttled {
            status: None,
            retry_after: None,
        };
    }
    Failure::Transient(error_chain(err))
}

fn is_connection_refused(err: &reqwest::Error) -> bool {
    let mut source: Option<&(dyn std::error::Error + 'static)> = Some(err);
    while let Some(e) = source {
        if let Some(io) = e.downcast_ref::<std::io::Error>()
            && io.kind() == std::io::ErrorKind::ConnectionRefused
        {
            return true;
        }
        source = e.source();
    }
    false
}

pub fn error_chain(err: &dyn std::error::Error) -> String {
    let mut out = err.to_string();
    let mut source = err.source();
    while let Some(e) = source {
        let s = e.to_string();
        if !out.contains(&s) {
            out.push_str(": ");
            out.push_str(&s);
        }
        source = e.source();
    }
    out
}

fn retry_after(headers: &HeaderMap) -> Option<Duration> {
    let v = headers
        .get(header::RETRY_AFTER)?
        .to_str()
        .ok()?
        .trim()
        .parse::<u64>()
        .ok()?;
    Some(Duration::from_secs(v.min(120)))
}

/// `Content-Range: bytes a-b/total` → (a, b, total); `bytes */total` → (None, total).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ContentRange {
    pub start: Option<u64>,
    pub end: Option<u64>,
    pub total: Option<u64>,
}

pub fn content_range(headers: &HeaderMap) -> Option<ContentRange> {
    let v = headers.get(header::CONTENT_RANGE)?.to_str().ok()?.trim();
    let rest = v.strip_prefix("bytes")?.trim_start();
    let (range, total) = rest.split_once('/')?;
    let total = match total.trim() {
        "*" => None,
        t => Some(t.parse().ok()?),
    };
    let range = range.trim();
    if range == "*" {
        return Some(ContentRange {
            start: None,
            end: None,
            total,
        });
    }
    let (a, b) = range.split_once('-')?;
    Some(ContentRange {
        start: Some(a.trim().parse().ok()?),
        end: Some(b.trim().parse().ok()?),
        total,
    })
}

pub fn content_length(headers: &HeaderMap) -> Option<u64> {
    headers
        .get(header::CONTENT_LENGTH)?
        .to_str()
        .ok()?
        .trim()
        .parse()
        .ok()
}

pub fn header_string(headers: &HeaderMap, name: header::HeaderName) -> Option<String> {
    let v = headers.get(name)?.to_str().ok()?.trim();
    (!v.is_empty()).then(|| v.to_string())
}

pub fn mime_essence(headers: &HeaderMap) -> Option<String> {
    let v = header_string(headers, header::CONTENT_TYPE)?;
    let essence = v.split(';').next()?.trim().to_ascii_lowercase();
    (!essence.is_empty()).then_some(essence)
}

/// Resource validators as sent by the server.
#[derive(Debug, Clone, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct Validators {
    pub etag: Option<String>,
    pub last_modified: Option<String>,
}

impl Validators {
    pub fn from_headers(headers: &HeaderMap) -> Self {
        Self {
            etag: header_string(headers, header::ETAG),
            last_modified: header_string(headers, header::LAST_MODIFIED),
        }
    }

    /// Value for `If-Range`: a strong ETag, else Last-Modified (weak ETags are not allowed there).
    pub fn if_range(&self) -> Option<&str> {
        match &self.etag {
            Some(e) if !e.starts_with("W/") => Some(e.as_str()),
            _ => self.last_modified.as_deref(),
        }
    }

    /// Returns a reason when `other` (from a fresh response) proves the resource changed.
    pub fn conflict_with(&self, other: &Validators) -> Option<String> {
        if let (Some(a), Some(b)) = (&self.etag, &other.etag)
            && strip_weak(a) != strip_weak(b)
        {
            return Some(format!("ETag changed ({a} → {b})"));
        }
        if let (Some(a), Some(b)) = (&self.last_modified, &other.last_modified)
            && a != b
        {
            return Some(format!("Last-Modified changed ({a} → {b})"));
        }
        None
    }

    /// True when both sides carry at least one comparable validator and all comparable ones agree.
    pub fn confirms(&self, other: &Validators) -> bool {
        let etag = matches!((&self.etag, &other.etag), (Some(_), Some(_)));
        let lm = matches!(
            (&self.last_modified, &other.last_modified),
            (Some(_), Some(_))
        );
        (etag || lm) && self.conflict_with(other).is_none()
    }

    pub fn merge_missing(&mut self, other: &Validators) {
        if self.etag.is_none() {
            self.etag = other.etag.clone();
        }
        if self.last_modified.is_none() {
            self.last_modified = other.last_modified.clone();
        }
    }
}

fn strip_weak(tag: &str) -> &str {
    tag.strip_prefix("W/").unwrap_or(tag)
}

/// Reads at most `limit` bytes of a response body.
pub async fn read_body_limited(mut resp: Response, limit: usize) -> Result<Vec<u8>, Failure> {
    let mut out = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|e| classify_error(&e))? {
        if out.len() + chunk.len() > limit {
            return Err(Failure::Fatal(EngineError::unsupported(format!(
                "response larger than {} bytes",
                limit
            ))));
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn content_range_parsing() {
        let mut h = HeaderMap::new();
        h.insert(
            header::CONTENT_RANGE,
            HeaderValue::from_static("bytes 0-99/1000"),
        );
        assert_eq!(
            content_range(&h),
            Some(ContentRange {
                start: Some(0),
                end: Some(99),
                total: Some(1000)
            })
        );
        h.insert(
            header::CONTENT_RANGE,
            HeaderValue::from_static("bytes 5-9/*"),
        );
        assert_eq!(
            content_range(&h),
            Some(ContentRange {
                start: Some(5),
                end: Some(9),
                total: None
            })
        );
        h.insert(header::CONTENT_RANGE, HeaderValue::from_static("bytes */0"));
        assert_eq!(
            content_range(&h),
            Some(ContentRange {
                start: None,
                end: None,
                total: Some(0)
            })
        );
    }

    #[test]
    fn credentials_are_scoped_to_the_exact_origin() {
        let base = RequestCtx::from_native(&NativeRequest {
            url: "https://media.example.co.uk/watch/index.m3u8".into(),
            headers: [
                ("Cookie", "s=1"),
                ("authorization", "Bearer t"),
                ("Proxy-Authorization", "Basic p"),
                ("Referer", "https://media.example.co.uk/watch"),
                ("User-Agent", "UA"),
            ]
            .into_iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect(),
        })
        .unwrap();
        let names = |url: &str| -> Vec<String> {
            let mut n: Vec<String> = base
                .for_url(&Url::parse(url).unwrap())
                .headers
                .into_iter()
                .map(|(k, _)| k.to_ascii_lowercase())
                .collect();
            n.sort();
            n
        };
        let all = [
            "authorization",
            "cookie",
            "proxy-authorization",
            "referer",
            "user-agent",
        ];
        let public = ["referer", "user-agent"];
        assert_eq!(names("https://media.example.co.uk/seg/1.ts"), all);
        assert_eq!(names("https://MEDIA.example.co.uk:443/k.key"), all);
        for other in [
            "https://evil.co.uk/1.ts",
            "https://cdn.example.co.uk/1.ts",
            "https://media.example.co.uk:8443/1.ts",
            "http://media.example.co.uk/1.ts",
            "http://media.example.co.uk:443/1.ts",
        ] {
            assert_eq!(names(other), public, "{other}");
        }
        let gh = RequestCtx::from_native(&NativeRequest {
            url: "https://x.github.io/v.mpd".into(),
            headers: [("Cookie".to_string(), "s=1".to_string())].into(),
        })
        .unwrap();
        assert!(
            gh.for_url(&Url::parse("https://y.github.io/1.m4s").unwrap())
                .headers
                .is_empty()
        );
    }

    #[test]
    fn validators() {
        let a = Validators {
            etag: Some("W/\"x\"".into()),
            last_modified: Some("Mon".into()),
        };
        assert_eq!(a.if_range(), Some("Mon"));
        let b = Validators {
            etag: Some("\"x\"".into()),
            last_modified: None,
        };
        assert!(a.conflict_with(&b).is_none());
        assert!(a.confirms(&b));
        let c = Validators {
            etag: Some("\"y\"".into()),
            last_modified: None,
        };
        assert!(a.conflict_with(&c).is_some());
        assert!(!Validators::default().confirms(&b));
    }
}
