//! HLS (RFC 8216) playlist parsing and download planning. VOD only; AES-128 is supported, SAMPLE-AES and
//! key systems other than `identity` are rejected as DRM.

use std::collections::HashMap;

use reqwest::Client;
use url::Url;

use crate::NativeVariant;
use crate::error::EngineError;
use crate::net::{Failure, RequestCtx};
use crate::stream::{self, KeyRef, MediaSegment, Resource, StreamPlan, TrackKind, TrackPlan};

#[derive(Debug, Clone, PartialEq)]
pub enum Playlist {
    Master(Master),
    Media(MediaPlaylist),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Master {
    pub variants: Vec<Variant>,
    pub renditions: Vec<Rendition>,
    pub session_keys: Vec<HashMap<String, String>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Variant {
    pub id: String,
    pub uri: Url,
    pub bandwidth: u64,
    pub width: u32,
    pub height: u32,
    pub codecs: Option<String>,
    pub audio_group: Option<String>,
}

impl Variant {
    pub fn audio_only(&self) -> bool {
        self.height == 0
            && self.codecs.as_deref().is_some_and(|c| {
                c.split(',').all(|codec| {
                    let c = codec.trim();
                    c.starts_with("mp4a")
                        || c.starts_with("ac-3")
                        || c.starts_with("ec-3")
                        || c.starts_with("opus")
                        || c.starts_with("fLaC")
                })
            })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Rendition {
    pub kind: String,
    pub group: String,
    pub name: String,
    pub default: bool,
    pub autoselect: bool,
    pub uri: Option<Url>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct MediaPlaylist {
    pub segments: Vec<Segment>,
    pub ended: bool,
    pub media_sequence: u64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Segment {
    pub uri: Url,
    pub duration: f64,
    /// (offset, length)
    pub range: Option<(u64, u64)>,
    pub key: Option<Key>,
    pub map: Option<Map>,
    pub sequence: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Key {
    pub method: String,
    pub uri: Option<Url>,
    pub iv: Option<[u8; 16]>,
    pub keyformat: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Map {
    pub uri: Url,
    pub range: Option<(u64, u64)>,
    /// Key in force where the map was declared.
    pub key: Option<Key>,
}

pub fn is_playlist(text: &str) -> bool {
    text.trim_start_matches('\u{feff}')
        .trim_start()
        .starts_with("#EXTM3U")
}

pub fn parse(text: &str, base: &Url) -> Result<Playlist, EngineError> {
    if !is_playlist(text) {
        return Err(EngineError::unsupported("not an HLS playlist"));
    }
    if text.contains("#EXT-X-STREAM-INF") {
        parse_master(text, base).map(Playlist::Master)
    } else {
        parse_media(text, base).map(Playlist::Media)
    }
}

fn lines(text: &str) -> impl Iterator<Item = &str> {
    text.lines().map(str::trim).filter(|l| !l.is_empty())
}

fn resolve(base: &Url, uri: &str) -> Result<Url, EngineError> {
    base.join(uri.trim())
        .map_err(|e| EngineError::unsupported(format!("bad URI \"{uri}\" in playlist: {e}")))
}

/// `KEY=VALUE,KEY="quoted, value"` attribute lists.
pub fn attributes(s: &str) -> HashMap<String, String> {
    let mut out = HashMap::new();
    let bytes: Vec<char> = s.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        while i < bytes.len() && (bytes[i] == ',' || bytes[i].is_whitespace()) {
            i += 1;
        }
        let ks = i;
        while i < bytes.len() && bytes[i] != '=' && bytes[i] != ',' {
            i += 1;
        }
        let key: String = bytes[ks..i].iter().collect::<String>().trim().to_string();
        if i >= bytes.len() || bytes[i] == ',' {
            continue;
        }
        i += 1;
        let value = if i < bytes.len() && bytes[i] == '"' {
            i += 1;
            let vs = i;
            while i < bytes.len() && bytes[i] != '"' {
                i += 1;
            }
            let v: String = bytes[vs..i].iter().collect();
            i += 1;
            v
        } else {
            let vs = i;
            while i < bytes.len() && bytes[i] != ',' {
                i += 1;
            }
            bytes[vs..i].iter().collect::<String>().trim().to_string()
        };
        if !key.is_empty() {
            out.insert(key.to_ascii_uppercase(), value);
        }
    }
    out
}

fn tag_value<'a>(line: &'a str, tag: &str) -> Option<&'a str> {
    line.strip_prefix(tag)?.strip_prefix(':')
}

fn parse_resolution(v: &str) -> (u32, u32) {
    let mut it = v.split(['x', 'X']);
    let w = it.next().and_then(|s| s.trim().parse().ok()).unwrap_or(0);
    let h = it.next().and_then(|s| s.trim().parse().ok()).unwrap_or(0);
    (w, h)
}

fn parse_master(text: &str, base: &Url) -> Result<Master, EngineError> {
    let mut variants = Vec::new();
    let mut renditions = Vec::new();
    let mut session_keys = Vec::new();
    let mut pending: Option<HashMap<String, String>> = None;
    for line in lines(text) {
        if let Some(v) = tag_value(line, "#EXT-X-STREAM-INF") {
            pending = Some(attributes(v));
        } else if let Some(v) = tag_value(line, "#EXT-X-MEDIA") {
            let a = attributes(v);
            renditions.push(Rendition {
                kind: a.get("TYPE").cloned().unwrap_or_default(),
                group: a.get("GROUP-ID").cloned().unwrap_or_default(),
                name: a.get("NAME").cloned().unwrap_or_default(),
                default: a
                    .get("DEFAULT")
                    .is_some_and(|v| v.eq_ignore_ascii_case("YES")),
                autoselect: a
                    .get("AUTOSELECT")
                    .is_some_and(|v| v.eq_ignore_ascii_case("YES")),
                uri: a.get("URI").map(|u| resolve(base, u)).transpose()?,
            });
        } else if let Some(v) = tag_value(line, "#EXT-X-SESSION-KEY") {
            session_keys.push(attributes(v));
        } else if !line.starts_with('#') {
            if let Some(a) = pending.take() {
                let (width, height) = a
                    .get("RESOLUTION")
                    .map(|r| parse_resolution(r))
                    .unwrap_or((0, 0));
                let bandwidth = a
                    .get("BANDWIDTH")
                    .or_else(|| a.get("AVERAGE-BANDWIDTH"))
                    .and_then(|b| b.parse().ok())
                    .unwrap_or(0);
                variants.push(Variant {
                    id: String::new(),
                    uri: resolve(base, line)?,
                    bandwidth,
                    width,
                    height,
                    codecs: a.get("CODECS").cloned(),
                    audio_group: a.get("AUDIO").cloned(),
                });
            }
        }
    }
    if variants.is_empty() {
        return Err(EngineError::unsupported(
            "master playlist lists no variants",
        ));
    }
    // Ids derive from the playlist's own order, so they are stable across re-fetches with new tokens.
    let mut seen: HashMap<String, usize> = HashMap::new();
    for v in &mut variants {
        let base_id = format!("{}@{}x{}", v.bandwidth, v.width, v.height);
        let n = seen.entry(base_id.clone()).or_insert(0);
        v.id = if *n == 0 {
            base_id
        } else {
            format!("{base_id}#{n}")
        };
        *n += 1;
    }
    variants.sort_by(|a, b| b.height.cmp(&a.height).then(b.bandwidth.cmp(&a.bandwidth)));
    Ok(Master {
        variants,
        renditions,
        session_keys,
    })
}

fn parse_hex_iv(v: &str) -> Option<[u8; 16]> {
    let hex = v.strip_prefix("0x").or_else(|| v.strip_prefix("0X"))?;
    let hex = format!("{hex:0>32}");
    if hex.len() != 32 {
        return None;
    }
    let mut iv = [0u8; 16];
    for (i, b) in iv.iter_mut().enumerate() {
        *b = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(iv)
}

fn parse_byterange(v: &str) -> Option<(u64, Option<u64>)> {
    let v = v.trim().trim_matches('"');
    match v.split_once('@') {
        Some((len, off)) => Some((len.trim().parse().ok()?, Some(off.trim().parse().ok()?))),
        None => Some((v.parse().ok()?, None)),
    }
}

fn parse_media(text: &str, base: &Url) -> Result<MediaPlaylist, EngineError> {
    let mut segments = Vec::new();
    let mut media_sequence = 0u64;
    let mut ended = false;
    let mut duration: Option<f64> = None;
    let mut range: Option<(u64, Option<u64>)> = None;
    let mut key: Option<Key> = None;
    let mut map: Option<Map> = None;
    let mut gap = false;
    let mut last_range_end: Option<(Url, u64)> = None;
    for line in lines(text) {
        if let Some(v) = tag_value(line, "#EXTINF") {
            let d = v.split(',').next().unwrap_or("").trim();
            duration = Some(d.parse().unwrap_or(0.0));
        } else if let Some(v) = tag_value(line, "#EXT-X-MEDIA-SEQUENCE") {
            media_sequence = v.trim().parse().unwrap_or(0);
        } else if let Some(v) = tag_value(line, "#EXT-X-BYTERANGE") {
            range = parse_byterange(v);
        } else if let Some(v) = tag_value(line, "#EXT-X-KEY") {
            let a = attributes(v);
            let method = a
                .get("METHOD")
                .cloned()
                .unwrap_or_else(|| "NONE".into())
                .to_ascii_uppercase();
            key = if method == "NONE" {
                None
            } else {
                Some(Key {
                    method,
                    uri: a.get("URI").map(|u| resolve(base, u)).transpose()?,
                    iv: a.get("IV").and_then(|iv| parse_hex_iv(iv)),
                    keyformat: a.get("KEYFORMAT").cloned(),
                })
            };
        } else if let Some(v) = tag_value(line, "#EXT-X-MAP") {
            let a = attributes(v);
            let uri = a
                .get("URI")
                .ok_or_else(|| EngineError::unsupported("EXT-X-MAP without URI"))?;
            let r = a
                .get("BYTERANGE")
                .and_then(|b| parse_byterange(b))
                .map(|(len, off)| (off.unwrap_or(0), len));
            map = Some(Map {
                uri: resolve(base, uri)?,
                range: r,
                key: key.clone(),
            });
        } else if line == "#EXT-X-ENDLIST" {
            ended = true;
        } else if let Some(v) = tag_value(line, "#EXT-X-PLAYLIST-TYPE") {
            if v.trim().eq_ignore_ascii_case("VOD") {
                ended = true;
            }
        } else if line == "#EXT-X-GAP" {
            gap = true;
        } else if !line.starts_with('#') {
            let uri = resolve(base, line)?;
            let sequence = media_sequence + segments.len() as u64;
            let seg_range = match range.take() {
                Some((len, Some(off))) => Some((off, len)),
                Some((len, None)) => {
                    let off = match &last_range_end {
                        Some((u, end)) if *u == uri => *end,
                        _ => 0,
                    };
                    Some((off, len))
                }
                None => None,
            };
            last_range_end = seg_range.map(|(o, l)| (uri.clone(), o + l));
            let d = duration.take().unwrap_or(0.0);
            if std::mem::take(&mut gap) {
                continue;
            }
            segments.push(Segment {
                uri,
                duration: d,
                range: seg_range,
                key: key.clone(),
                map: map.clone(),
                sequence,
            });
        }
    }
    Ok(MediaPlaylist {
        segments,
        ended,
        media_sequence,
    })
}

fn check_key(key: &Key) -> Result<(), EngineError> {
    if key.method != "AES-128" {
        return Err(EngineError::unsupported(format!(
            "{} encrypted (DRM) streams are not supported",
            key.method
        )));
    }
    if let Some(f) = &key.keyformat
        && !f.eq_ignore_ascii_case("identity")
    {
        return Err(EngineError::unsupported(format!(
            "DRM key system \"{f}\" is not supported"
        )));
    }
    if key.uri.is_none() {
        return Err(EngineError::unsupported("AES-128 key without URI"));
    }
    Ok(())
}

pub fn check_session_keys(master: &Master) -> Result<(), EngineError> {
    for a in &master.session_keys {
        let method = a
            .get("METHOD")
            .map(|m| m.to_ascii_uppercase())
            .unwrap_or_default();
        let format = a.get("KEYFORMAT").cloned();
        if method != "NONE"
            && (method != "AES-128" || format.is_some_and(|f| !f.eq_ignore_ascii_case("identity")))
        {
            return Err(EngineError::unsupported("DRM-protected stream"));
        }
    }
    Ok(())
}

/// Validates a media playlist for download (VOD, supported encryption).
pub fn check_media(m: &MediaPlaylist) -> Result<(), EngineError> {
    if !m.ended {
        return Err(EngineError::unsupported("live stream"));
    }
    if m.segments.is_empty() {
        return Err(EngineError::unsupported("playlist has no segments"));
    }
    for s in &m.segments {
        if let Some(k) = &s.key {
            check_key(k)?;
        }
        if let Some(k) = s.map.as_ref().and_then(|m| m.key.as_ref()) {
            check_key(k)?;
        }
    }
    Ok(())
}

pub fn variants(master: &Master) -> Vec<NativeVariant> {
    master
        .variants
        .iter()
        .map(|v| {
            stream::native_variant(v.id.clone(), v.height, v.width, v.bandwidth, v.audio_only())
        })
        .collect()
}

pub const SINGLE_VARIANT_ID: &str = "default";

pub fn single_variant() -> NativeVariant {
    NativeVariant {
        id: SINGLE_VARIANT_ID.into(),
        label: "Default".into(),
        bandwidth: 0,
        width: 0,
        height: 0,
    }
}

/// Chosen id, else the same height at the closest bandwidth, else the best variant.
pub fn choose_variant<'a>(master: &'a Master, id: Option<&str>) -> &'a Variant {
    if let Some(id) = id {
        if let Some(v) = master.variants.iter().find(|v| v.id == id) {
            return v;
        }
        if let Some((bw, rest)) = id.split_once('@') {
            let bw: u64 = bw.parse().unwrap_or(0);
            let h = rest
                .split(['#'])
                .next()
                .map(parse_resolution)
                .map(|r| r.1)
                .unwrap_or(0);
            if let Some(v) = master
                .variants
                .iter()
                .filter(|v| v.height == h)
                .min_by_key(|v| v.bandwidth.abs_diff(bw))
            {
                return v;
            }
        }
    }
    &master.variants[0]
}

fn to_track(m: &MediaPlaylist, kind: TrackKind) -> Result<TrackPlan, EngineError> {
    check_media(m)?;
    let mut inits: Vec<Resource> = Vec::new();
    let mut segments = Vec::with_capacity(m.segments.len());
    for s in &m.segments {
        let init = match &s.map {
            Some(map) => {
                let key = map.key.as_ref().map(|k| KeyRef {
                    uri: k.uri.clone().expect("checked"),
                    iv: k.iv.unwrap_or_else(|| stream::sequence_iv(s.sequence)),
                });
                let res = Resource {
                    url: map.uri.clone(),
                    range: map.range,
                    key,
                };
                Some(match inits.iter().position(|r| *r == res) {
                    Some(i) => i,
                    None => {
                        inits.push(res);
                        inits.len() - 1
                    }
                })
            }
            None => None,
        };
        let key = s.key.as_ref().map(|k| KeyRef {
            uri: k.uri.clone().expect("checked"),
            iv: k.iv.unwrap_or_else(|| stream::sequence_iv(s.sequence)),
        });
        segments.push(MediaSegment {
            res: Resource {
                url: s.uri.clone(),
                range: s.range,
                key,
            },
            init,
            duration: s.duration,
            whole_file: false,
        });
    }
    Ok(TrackPlan {
        kind,
        inits,
        segments,
    })
}

fn container_of(track: &TrackPlan) -> String {
    if !track.inits.is_empty() {
        return "fmp4".into();
    }
    let path = track
        .segments
        .first()
        .map(|s| s.res.url.path().to_ascii_lowercase())
        .unwrap_or_default();
    if path.ends_with(".m4s")
        || path.ends_with(".mp4")
        || path.ends_with(".m4v")
        || path.ends_with(".cmfv")
    {
        "fmp4".into()
    } else {
        "ts".into()
    }
}

async fn media_playlist(
    client: &Client,
    req: &RequestCtx,
    url: &Url,
) -> Result<MediaPlaylist, Failure> {
    let (text, final_url) = stream::fetch_manifest(client, req, url).await?;
    match parse(&text, &final_url).map_err(Failure::Fatal)? {
        Playlist::Media(m) => Ok(m),
        Playlist::Master(_) => Err(Failure::Fatal(EngineError::unsupported(
            "nested master playlist",
        ))),
    }
}

/// Resolves the task's playlist into tracks: the chosen variant plus its separate audio rendition.
pub async fn plan(
    client: &Client,
    req: &RequestCtx,
    variant_id: Option<&str>,
) -> Result<StreamPlan, Failure> {
    let (text, final_url) = stream::fetch_manifest(client, req, &req.url).await?;
    let master = match parse(&text, &final_url).map_err(Failure::Fatal)? {
        Playlist::Media(m) => {
            let track = to_track(&m, TrackKind::Main).map_err(Failure::Fatal)?;
            let container = container_of(&track);
            return Ok(StreamPlan {
                tracks: vec![track],
                container,
            });
        }
        Playlist::Master(master) => master,
    };
    check_session_keys(&master).map_err(Failure::Fatal)?;
    let variant = choose_variant(&master, variant_id);
    let main = media_playlist(client, req, &variant.uri).await?;
    let main_track = to_track(&main, TrackKind::Main).map_err(Failure::Fatal)?;
    let container = container_of(&main_track);
    let mut tracks = vec![main_track];
    if let Some(group) = &variant.audio_group {
        let candidates: Vec<&Rendition> = master
            .renditions
            .iter()
            .filter(|r| {
                r.kind.eq_ignore_ascii_case("AUDIO") && &r.group == group && r.uri.is_some()
            })
            .collect();
        let chosen = candidates
            .iter()
            .find(|r| r.default)
            .or_else(|| candidates.iter().find(|r| r.autoselect))
            .or_else(|| candidates.first());
        if let Some(r) = chosen
            && let Some(uri) = &r.uri
            && uri != &variant.uri
        {
            let audio = media_playlist(client, req, uri).await?;
            tracks.push(to_track(&audio, TrackKind::Audio).map_err(Failure::Fatal)?);
        }
    }
    Ok(StreamPlan { tracks, container })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base() -> Url {
        Url::parse("https://cdn.test/v/master.m3u8?tok=1").unwrap()
    }

    #[test]
    fn master_parsing() {
        let text = "#EXTM3U\n\
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",DEFAULT=YES,URI=\"audio/en.m3u8\"\n\
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401e,mp4a.40.2\",AUDIO=\"aud\"\n\
low/index.m3u8\n\
#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO=\"aud\"\n\
hi/index.m3u8\n\
#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100000,URI=\"iframe.m3u8\"\n";
        let Playlist::Master(m) = parse(text, &base()).unwrap() else {
            panic!()
        };
        assert_eq!(m.variants.len(), 2);
        assert_eq!(m.variants[0].height, 1080);
        assert_eq!(m.variants[0].id, "5000000@1920x1080");
        assert_eq!(
            m.variants[0].uri.as_str(),
            "https://cdn.test/v/hi/index.m3u8"
        );
        assert_eq!(
            m.renditions[0].uri.as_ref().unwrap().as_str(),
            "https://cdn.test/v/audio/en.m3u8"
        );
        let v = variants(&m);
        assert_eq!(v[0].label, "1080p · 5.0 Mbps");
        assert_eq!(choose_variant(&m, Some("800000@640x360")).height, 360);
        assert_eq!(choose_variant(&m, Some("810000@640x360")).height, 360);
        assert_eq!(choose_variant(&m, None).height, 1080);
    }

    #[test]
    fn media_parsing() {
        let text = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:7\n\
#EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.test/k1\",IV=0x000102030405060708090a0b0c0d0e0f\n\
#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"700@0\"\n\
#EXTINF:6.0,\n#EXT-X-BYTERANGE:1000@700\nall.mp4\n\
#EXTINF:6.0,\n#EXT-X-BYTERANGE:500\nall.mp4\n\
#EXT-X-KEY:METHOD=AES-128,URI=\"k2\"\n\
#EXT-X-DISCONTINUITY\n#EXTINF:4.5,title\nseg3.m4s\n#EXT-X-ENDLIST\n";
        let Playlist::Media(m) = parse(text, &base()).unwrap() else {
            panic!()
        };
        assert!(m.ended);
        assert_eq!(m.segments.len(), 3);
        assert_eq!(m.segments[0].range, Some((700, 1000)));
        assert_eq!(m.segments[1].range, Some((1700, 500)));
        assert_eq!(m.segments[2].sequence, 9);
        assert_eq!(m.segments[0].key.as_ref().unwrap().iv.unwrap()[15], 0x0f);
        assert!(m.segments[2].key.as_ref().unwrap().iv.is_none());
        let t = to_track(&m, TrackKind::Main).unwrap();
        assert_eq!(t.inits.len(), 1);
        assert_eq!(
            t.segments[2].res.key.as_ref().unwrap().iv,
            stream::sequence_iv(9)
        );
        assert_eq!(container_of(&t), "fmp4");
    }

    #[test]
    fn rejects_live_and_drm() {
        let live = "#EXTM3U\n#EXTINF:6,\na.ts\n";
        let Playlist::Media(m) = parse(live, &base()).unwrap() else {
            panic!()
        };
        assert_eq!(check_media(&m).unwrap_err().message, "live stream");
        let drm = "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n";
        let Playlist::Media(m) = parse(drm, &base()).unwrap() else {
            panic!()
        };
        assert_eq!(
            check_media(&m).unwrap_err().code,
            crate::NativeErrorCode::Unsupported
        );
    }
}
