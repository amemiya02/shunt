//! Metadata resolution without burning single-use links: one `GET` with `Range: bytes=0-`, headers only
//! (manifests are small and their body is read).
//!
//! The result keeps the request exactly as given even after redirects: every later connection starts
//! from it again, so credentials are re-scoped by the HTTP client on each hop and a short-lived signed
//! redirect target is never pinned. Only the file name and manifest classification use the final URL.

use reqwest::header;
use reqwest::{Response, StatusCode};

use crate::dash;
use crate::engine::EngineShared;
use crate::error::{EngineError, NativeErrorCode};
use crate::hls;
use crate::names;
use crate::net::{self, Failure, RequestCtx, Validators};
use crate::stream::{self, MANIFEST_LIMIT};
use crate::{NativeProbeResult, NativeTaskKind};

const SNIFF_MAX_LENGTH: u64 = 2 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Manifest {
    Hls,
    Dash,
}

fn classify_manifest(path: &str, mime: Option<&str>) -> Option<Manifest> {
    let path = path.to_ascii_lowercase();
    let mime = mime.unwrap_or("");
    if path.ends_with(".m3u8") || path.ends_with(".m3u") || mime.contains("mpegurl") {
        Some(Manifest::Hls)
    } else if path.ends_with(".mpd") || mime.contains("dash+xml") {
        Some(Manifest::Dash)
    } else {
        None
    }
}

fn sniff(body: &[u8]) -> Option<Manifest> {
    let head = String::from_utf8_lossy(&body[..body.len().min(4096)]);
    if hls::is_playlist(&head) {
        Some(Manifest::Hls)
    } else if head.contains("<MPD") {
        Some(Manifest::Dash)
    } else {
        None
    }
}

fn failure_to_error(f: Failure) -> EngineError {
    match f {
        Failure::Expired(s) => EngineError::new(NativeErrorCode::LinkExpired, format!("HTTP {s}")),
        Failure::Throttled {
            status: Some(s), ..
        } => EngineError::http_status(s),
        Failure::Throttled { status: None, .. } => EngineError::network("connection refused"),
        Failure::Transient(m) => EngineError::network(m),
        Failure::Fatal(e) => e,
    }
}

pub async fn probe(
    shared: &EngineShared,
    req: RequestCtx,
) -> Result<NativeProbeResult, EngineError> {
    let client = shared.client()?;
    let send = net::get(&client, &req, Some((0, None)), None).send();
    let resp = match tokio::time::timeout(shared.tuning.probe_timeout, send).await {
        Err(_) => return Err(EngineError::network("timed out waiting for the server")),
        Ok(Err(e)) => return Err(failure_to_error(net::classify_error(&e))),
        Ok(Ok(r)) => r,
    };
    let status = resp.status();
    let final_url = resp.url().clone();
    let headers = resp.headers().clone();
    let mime = net::mime_essence(&headers);
    let cd = headers
        .get(header::CONTENT_DISPOSITION)
        .map(|v| v.as_bytes().to_vec());
    let validators = Validators::from_headers(&headers);
    let file_name = names::derive_file_name(cd.as_deref(), &final_url, mime.as_deref());

    if status == StatusCode::RANGE_NOT_SATISFIABLE
        && net::content_range(&headers).and_then(|c| c.total) == Some(0)
    {
        return Ok(NativeProbeResult {
            kind: NativeTaskKind::Http,
            request: req.to_native(),
            file_name,
            total_bytes: 0,
            resumable: false,
            mime_type: mime,
            etag: validators.etag,
            last_modified: validators.last_modified,
            variants: Vec::new(),
        });
    }
    if status != StatusCode::OK && status != StatusCode::PARTIAL_CONTENT {
        return Err(failure_to_error(net::classify_status(&resp)));
    }
    let resumable = status == StatusCode::PARTIAL_CONTENT;
    let total = if resumable {
        net::content_range(&headers).and_then(|c| c.total)
    } else {
        net::content_length(&headers)
    };

    let mut manifest = classify_manifest(final_url.path(), mime.as_deref());
    let sniffable = matches!(
        mime.as_deref(),
        None | Some("text/plain") | Some("application/octet-stream") | Some("binary/octet-stream")
    ) && total.is_none_or(|t| t <= SNIFF_MAX_LENGTH);
    if manifest.is_none() && !sniffable {
        return Ok(NativeProbeResult {
            kind: NativeTaskKind::Http,
            request: req.to_native(),
            file_name,
            total_bytes: total.map(|t| t as i64).unwrap_or(-1),
            resumable,
            mime_type: mime,
            etag: validators.etag,
            last_modified: validators.last_modified,
            variants: Vec::new(),
        });
    }

    let mut resp: Response = resp;
    let mut body = Vec::new();
    if manifest.is_none() {
        let first = resp
            .chunk()
            .await
            .map_err(|e| failure_to_error(net::classify_error(&e)))?;
        if let Some(chunk) = first {
            body.extend_from_slice(&chunk);
        }
        manifest = sniff(&body);
        if manifest.is_none() {
            return Ok(NativeProbeResult {
                kind: NativeTaskKind::Http,
                request: req.to_native(),
                file_name,
                total_bytes: total.map(|t| t as i64).unwrap_or(-1),
                resumable,
                mime_type: mime,
                etag: validators.etag,
                last_modified: validators.last_modified,
                variants: Vec::new(),
            });
        }
    }
    let rest = net::read_body_limited(resp, MANIFEST_LIMIT)
        .await
        .map_err(failure_to_error)?;
    body.extend_from_slice(&rest);
    let text = stream::decode_text(&body);
    let (kind, variants) = match manifest.expect("set above") {
        Manifest::Hls => match hls::parse(&text, &final_url)? {
            hls::Playlist::Master(m) => {
                hls::check_session_keys(&m)?;
                (NativeTaskKind::Hls, hls::variants(&m))
            }
            hls::Playlist::Media(m) => {
                hls::check_media(&m)?;
                (NativeTaskKind::Hls, vec![hls::single_variant()])
            }
        },
        Manifest::Dash => {
            let mpd = dash::parse(&text, &final_url)?;
            dash::check(&mpd)?;
            (NativeTaskKind::Dash, dash::variants(&mpd))
        }
    };
    Ok(NativeProbeResult {
        kind,
        request: req.to_native(),
        file_name: names::stream_output_name(&file_name),
        total_bytes: -1,
        resumable: true,
        mime_type: mime,
        etag: None,
        last_modified: None,
        variants,
    })
}
