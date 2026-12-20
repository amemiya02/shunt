//! Download plans shared by HLS and DASH: tracks made of ordered, optionally encrypted, byte-ranged
//! resources.

use reqwest::{Client, StatusCode};
use url::Url;

use crate::NativeVariant;
use crate::error::EngineError;
use crate::net::{self, Failure, RequestCtx};

pub const MANIFEST_LIMIT: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct KeyRef {
    pub uri: Url,
    pub iv: [u8; 16],
}

/// A fetchable unit: whole URL or `(offset, length)` byte range of it, possibly AES-128-CBC encrypted.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct Resource {
    pub url: Url,
    pub range: Option<(u64, u64)>,
    pub key: Option<KeyRef>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct MediaSegment {
    pub res: Resource,
    /// Index into [TrackPlan::inits] of the initialisation section this segment needs.
    pub init: Option<usize>,
    pub duration: f64,
    /// A whole file of unknown size (DASH single-file representation on a server without ranges): it is
    /// streamed straight into the artifact instead of being held in memory. Never encrypted, never has an
    /// init section.
    pub whole_file: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrackKind {
    Main,
    Audio,
}

#[derive(Debug, Clone, PartialEq)]
pub struct TrackPlan {
    pub kind: TrackKind,
    pub inits: Vec<Resource>,
    pub segments: Vec<MediaSegment>,
}

impl TrackPlan {
    /// Exact byte size when every piece is a byte range (and nothing is encrypted).
    pub fn exact_size(&self) -> Option<u64> {
        let mut total = 0u64;
        let used: std::collections::BTreeSet<usize> =
            self.segments.iter().filter_map(|s| s.init).collect();
        for &i in &used {
            let r = &self.inits[i];
            if r.key.is_some() {
                return None;
            }
            total += r.range?.1;
        }
        for s in &self.segments {
            if s.res.key.is_some() {
                return None;
            }
            total += s.res.range?.1;
        }
        Some(total)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct StreamPlan {
    pub tracks: Vec<TrackPlan>,
    /// "ts", "fmp4" or "webm".
    pub container: String,
}

impl StreamPlan {
    /// Layout fingerprint (segment counts, durations, byte ranges) that ignores URLs, so a refreshed
    /// link with new tokens still matches while a different rendition or edit does not.
    pub fn signature(&self) -> u64 {
        let mut h = Fnv::new();
        h.write_u64(self.tracks.len() as u64);
        for t in &self.tracks {
            h.write_u64(t.segments.len() as u64);
            h.write_u64(t.inits.len() as u64);
            for s in &t.segments {
                h.write_u64((s.duration * 1000.0).round() as u64);
                if let Some((o, l)) = s.res.range {
                    h.write_u64(o);
                    h.write_u64(l);
                }
                h.write_u64(s.init.map(|i| i as u64 + 1).unwrap_or(0));
                h.write_u64(s.res.key.is_some() as u64);
            }
        }
        h.finish()
    }
}

struct Fnv(u64);

impl Fnv {
    fn new() -> Self {
        Self(0xcbf2_9ce4_8422_2325)
    }
    fn write_u64(&mut self, v: u64) {
        for b in v.to_le_bytes() {
            self.0 ^= b as u64;
            self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
        }
    }
    fn finish(&self) -> u64 {
        self.0
    }
}

/// "1080p · 5.2 Mbps", "5.2 Mbps", "Audio · 128 kbps".
pub fn variant_label(height: u32, bandwidth: u64, audio_only: bool) -> String {
    let rate = if bandwidth >= 1_000_000 {
        format!("{:.1} Mbps", bandwidth as f64 / 1_000_000.0)
    } else if bandwidth > 0 {
        format!("{} kbps", bandwidth.div_ceil(1000))
    } else {
        String::new()
    };
    let head = if audio_only {
        "Audio".to_string()
    } else if height > 0 {
        format!("{height}p")
    } else {
        String::new()
    };
    match (head.is_empty(), rate.is_empty()) {
        (false, false) => format!("{head} · {rate}"),
        (false, true) => head,
        (true, false) => rate,
        (true, true) => "Default".to_string(),
    }
}

pub fn native_variant(
    id: String,
    height: u32,
    width: u32,
    bandwidth: u64,
    audio_only: bool,
) -> NativeVariant {
    NativeVariant {
        id,
        label: variant_label(height, bandwidth, audio_only),
        bandwidth: bandwidth as i64,
        width: width as i32,
        height: height as i32,
    }
}

/// GETs a manifest with the task's headers (credentials only if `url` shares the task's origin); returns
/// its text and the final URL after redirects, which is the base for the URIs inside it.
pub async fn fetch_manifest(
    client: &Client,
    req: &RequestCtx,
    url: &Url,
) -> Result<(String, Url), Failure> {
    let resp = net::get(client, &req.for_url(url), None, None)
        .send()
        .await
        .map_err(|e| net::classify_error(&e))?;
    if resp.status() != StatusCode::OK && resp.status() != StatusCode::PARTIAL_CONTENT {
        return Err(net::classify_status(&resp));
    }
    let final_url = resp.url().clone();
    let body = net::read_body_limited(resp, MANIFEST_LIMIT).await?;
    Ok((decode_text(&body), final_url))
}

pub fn decode_text(body: &[u8]) -> String {
    let body = body.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(body);
    String::from_utf8_lossy(body).into_owned()
}

/// 16-byte big-endian media sequence number, the default HLS AES-128 IV.
pub fn sequence_iv(seq: u64) -> [u8; 16] {
    let mut iv = [0u8; 16];
    iv[8..].copy_from_slice(&seq.to_be_bytes());
    iv
}

pub fn decrypt_aes128(
    key: &[u8; 16],
    iv: &[u8; 16],
    data: &mut Vec<u8>,
) -> Result<(), EngineError> {
    use aes::cipher::{BlockModeDecrypt, KeyIvInit, block_padding::Pkcs7};
    if data.is_empty() || data.len() % 16 != 0 {
        return Err(EngineError::unknown(
            "encrypted segment is not a whole number of AES blocks",
        ));
    }
    let dec = cbc::Decryptor::<aes::Aes128>::new(key.into(), iv.into());
    let len = dec
        .decrypt_padded::<Pkcs7>(data.as_mut_slice())
        .map_err(|_| EngineError::unknown("AES-128 decryption failed (wrong key?)"))?
        .len();
    data.truncate(len);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn labels() {
        assert_eq!(variant_label(1080, 5_200_000, false), "1080p · 5.2 Mbps");
        assert_eq!(variant_label(0, 128_000, true), "Audio · 128 kbps");
        assert_eq!(variant_label(0, 0, false), "Default");
    }

    #[test]
    fn aes_roundtrip() {
        use aes::cipher::{BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
        let key = [7u8; 16];
        let iv = sequence_iv(42);
        let plain = b"hello transport stream payload".to_vec();
        let enc = cbc::Encryptor::<aes::Aes128>::new(&key.into(), &iv.into())
            .encrypt_padded_vec::<Pkcs7>(&plain);
        let mut data = enc;
        decrypt_aes128(&key, &iv, &mut data).unwrap();
        assert_eq!(data, plain);
    }
}
