//! MPEG-DASH (static MPD) parsing and download planning: SegmentTemplate (`$Number$`, `$Time$` with
//! SegmentTimeline, `$RepresentationID$`, `$Bandwidth$`), SegmentList and SegmentBase / plain BaseURL.

use std::collections::HashMap;

use reqwest::{Client, StatusCode};
use roxmltree::{Document, Node};
use url::Url;

use crate::NativeVariant;
use crate::error::EngineError;
use crate::net::{self, Failure, RequestCtx};
use crate::stream::{self, MediaSegment, Resource, StreamPlan, TrackKind, TrackPlan};

const MAX_SEGMENTS: u64 = 500_000;
/// Single-file representations are fetched in chunks of this size so resume works at chunk level.
const WHOLE_FILE_CHUNK: u64 = 4 << 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Video,
    Audio,
    Other,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Mpd {
    pub dynamic: bool,
    pub periods: Vec<Period>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Period {
    pub duration: Option<f64>,
    pub representations: Vec<Representation>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Representation {
    pub id: String,
    pub kind: Kind,
    pub bandwidth: u64,
    pub width: u32,
    pub height: u32,
    pub mime: String,
    pub protected: bool,
    pub base: Url,
    pub addressing: Addressing,
    pub adaptation_index: usize,
}

/// A SegmentList entry: absolute URL (None = the representation's BaseURL) and optional byte range.
pub type ListEntry = (Option<Url>, Option<(u64, u64)>);

#[derive(Debug, Clone, PartialEq)]
pub enum Addressing {
    Template(Template),
    List {
        init: Option<ListEntry>,
        segments: Vec<ListEntry>,
        durations: Vec<f64>,
    },
    Single,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Template {
    pub media: Option<String>,
    pub initialization: Option<String>,
    pub start_number: u64,
    pub timescale: u64,
    pub duration: Option<u64>,
    pub presentation_time_offset: u64,
    /// (t, d, r) entries.
    pub timeline: Option<Vec<(Option<u64>, u64, i64)>>,
}

fn local<'a>(n: &Node<'a, '_>) -> &'a str {
    n.tag_name().name()
}

fn children<'a, 'i>(n: Node<'a, 'i>, name: &'static str) -> impl Iterator<Item = Node<'a, 'i>> {
    n.children()
        .filter(move |c| c.is_element() && local(c) == name)
}

fn child<'a, 'i>(n: Node<'a, 'i>, name: &'static str) -> Option<Node<'a, 'i>> {
    children(n, name).next()
}

/// ISO-8601 duration (`PT1H2M3.5S`, `P1DT2H`) in seconds.
pub fn parse_duration(s: &str) -> Option<f64> {
    let s = s.trim();
    let rest = s.strip_prefix('P')?;
    let (date, time) = match rest.split_once('T') {
        Some((d, t)) => (d, t),
        None => (rest, ""),
    };
    let mut total = 0.0;
    let mut num = String::new();
    for c in date.chars() {
        match c {
            'Y' => total += num.parse::<f64>().ok()? * 365.0 * 86400.0,
            'M' => total += num.parse::<f64>().ok()? * 30.0 * 86400.0,
            'W' => total += num.parse::<f64>().ok()? * 7.0 * 86400.0,
            'D' => total += num.parse::<f64>().ok()? * 86400.0,
            _ => {
                num.push(c);
                continue;
            }
        }
        num.clear();
    }
    for c in time.chars() {
        match c {
            'H' => total += num.parse::<f64>().ok()? * 3600.0,
            'M' => total += num.parse::<f64>().ok()? * 60.0,
            'S' => total += num.parse::<f64>().ok()?,
            _ => {
                num.push(c);
                continue;
            }
        }
        num.clear();
    }
    Some(total)
}

fn join_base(base: &Url, node: Node) -> Result<Url, EngineError> {
    match child(node, "BaseURL").and_then(|b| b.text()) {
        Some(t) if !t.trim().is_empty() => base
            .join(t.trim())
            .map_err(|e| EngineError::unsupported(format!("bad BaseURL: {e}"))),
        _ => Ok(base.clone()),
    }
}

fn kind_of(mime: &str, content_type: Option<&str>, codecs: &str) -> Kind {
    let ct = content_type.unwrap_or("");
    if ct == "video" || mime.starts_with("video/") {
        return Kind::Video;
    }
    if ct == "audio" || mime.starts_with("audio/") {
        return Kind::Audio;
    }
    let c = codecs.to_ascii_lowercase();
    if ["avc", "hvc", "hev", "vp9", "vp09", "av01", "dvh"]
        .iter()
        .any(|p| c.starts_with(p))
    {
        Kind::Video
    } else if ["mp4a", "opus", "ac-3", "ec-3", "flac", "vorbis"]
        .iter()
        .any(|p| c.starts_with(p))
    {
        Kind::Audio
    } else {
        Kind::Other
    }
}

fn merge_template(nodes: &[Node]) -> Option<Template> {
    let mut attrs: HashMap<&str, String> = HashMap::new();
    let mut timeline = None;
    let mut found = false;
    for n in nodes {
        if let Some(t) = child(*n, "SegmentTemplate") {
            found = true;
            for a in t.attributes() {
                attrs.insert(a.name(), a.value().to_string());
            }
            if let Some(tl) = child(t, "SegmentTimeline") {
                timeline = Some(
                    children(tl, "S")
                        .filter_map(|s| {
                            let d = s.attribute("d")?.parse().ok()?;
                            Some((
                                s.attribute("t").and_then(|v| v.parse().ok()),
                                d,
                                s.attribute("r").and_then(|v| v.parse().ok()).unwrap_or(0),
                            ))
                        })
                        .collect(),
                );
            }
        }
    }
    if !found {
        return None;
    }
    let num = |k: &str| attrs.get(k).and_then(|v| v.parse::<u64>().ok());
    Some(Template {
        media: attrs.get("media").cloned(),
        initialization: attrs.get("initialization").cloned(),
        start_number: num("startNumber").unwrap_or(1),
        timescale: num("timescale").unwrap_or(1).max(1),
        duration: num("duration"),
        presentation_time_offset: num("presentationTimeOffset").unwrap_or(0),
        timeline,
    })
}

fn parse_range(v: Option<&str>) -> Option<(u64, u64)> {
    let (a, b) = v?.split_once('-')?;
    let a: u64 = a.trim().parse().ok()?;
    let b: u64 = b.trim().parse().ok()?;
    (b >= a).then_some((a, b - a + 1))
}

fn segment_list(nodes: &[Node], base: &Url) -> Result<Option<Addressing>, EngineError> {
    let Some(list) = nodes.iter().rev().find_map(|n| child(*n, "SegmentList")) else {
        return Ok(None);
    };
    let resolve = |s: Option<&str>| -> Result<Option<Url>, EngineError> {
        s.map(|u| {
            base.join(u)
                .map_err(|e| EngineError::unsupported(format!("bad SegmentURL: {e}")))
        })
        .transpose()
    };
    let init = match child(list, "Initialization") {
        Some(i) => Some((
            resolve(i.attribute("sourceURL"))?,
            parse_range(i.attribute("range")),
        )),
        None => None,
    };
    let timescale = list
        .attribute("timescale")
        .and_then(|v| v.parse::<f64>().ok())
        .unwrap_or(1.0)
        .max(1.0);
    let seg_dur = list
        .attribute("duration")
        .and_then(|v| v.parse::<f64>().ok())
        .unwrap_or(0.0)
        / timescale;
    let mut segments = Vec::new();
    for s in children(list, "SegmentURL") {
        segments.push((
            resolve(s.attribute("media"))?,
            parse_range(s.attribute("mediaRange")),
        ));
    }
    let durations = vec![seg_dur; segments.len()];
    Ok(Some(Addressing::List {
        init,
        segments,
        durations,
    }))
}

pub fn parse(text: &str, mpd_url: &Url) -> Result<Mpd, EngineError> {
    let doc =
        Document::parse(text).map_err(|e| EngineError::unsupported(format!("invalid MPD: {e}")))?;
    let root = doc.root_element();
    if local(&root) != "MPD" {
        return Err(EngineError::unsupported("not a DASH manifest"));
    }
    let dynamic = root.attribute("type").is_some_and(|t| t == "dynamic");
    let total = root
        .attribute("mediaPresentationDuration")
        .and_then(parse_duration);
    let mpd_base = join_base(mpd_url, root)?;
    let period_nodes: Vec<Node> = children(root, "Period").collect();
    let starts: Vec<Option<f64>> = period_nodes
        .iter()
        .map(|p| p.attribute("start").and_then(parse_duration))
        .collect();
    let mut periods = Vec::new();
    for (pi, p) in period_nodes.iter().enumerate() {
        let start = starts[pi].unwrap_or(0.0);
        let duration = p
            .attribute("duration")
            .and_then(parse_duration)
            .or_else(|| {
                starts
                    .get(pi + 1)
                    .copied()
                    .flatten()
                    .map(|next| next - start)
            })
            .or_else(|| total.map(|t| t - start));
        let period_base = join_base(&mpd_base, *p)?;
        let mut representations = Vec::new();
        for (ai, a) in children(*p, "AdaptationSet").enumerate() {
            let as_base = join_base(&period_base, a)?;
            let as_protected = child(a, "ContentProtection").is_some();
            for r in children(a, "Representation") {
                let mime = r
                    .attribute("mimeType")
                    .or_else(|| a.attribute("mimeType"))
                    .unwrap_or("")
                    .to_string();
                let codecs = r
                    .attribute("codecs")
                    .or_else(|| a.attribute("codecs"))
                    .unwrap_or("");
                let kind = kind_of(&mime, a.attribute("contentType"), codecs);
                let base = join_base(&as_base, r)?;
                let nodes = [*p, a, r];
                let addressing = if let Some(t) = merge_template(&nodes) {
                    Addressing::Template(t)
                } else if let Some(l) = segment_list(&nodes, &base)? {
                    l
                } else {
                    Addressing::Single
                };
                representations.push(Representation {
                    id: r.attribute("id").unwrap_or("").to_string(),
                    kind,
                    bandwidth: r
                        .attribute("bandwidth")
                        .and_then(|v| v.parse().ok())
                        .unwrap_or(0),
                    width: r
                        .attribute("width")
                        .or_else(|| a.attribute("width"))
                        .and_then(|v| v.parse().ok())
                        .unwrap_or(0),
                    height: r
                        .attribute("height")
                        .or_else(|| a.attribute("height"))
                        .and_then(|v| v.parse().ok())
                        .unwrap_or(0),
                    mime,
                    protected: as_protected || child(r, "ContentProtection").is_some(),
                    base,
                    addressing,
                    adaptation_index: ai,
                });
            }
        }
        periods.push(Period {
            duration,
            representations,
        });
    }
    if periods.is_empty() {
        return Err(EngineError::unsupported("MPD has no periods"));
    }
    Ok(Mpd { dynamic, periods })
}

fn main_kind(period: &Period) -> Kind {
    if period.representations.iter().any(|r| r.kind == Kind::Video) {
        Kind::Video
    } else {
        Kind::Audio
    }
}

fn variant_id(r: &Representation) -> String {
    if r.id.is_empty() {
        format!("{}@{}x{}", r.bandwidth, r.width, r.height)
    } else {
        r.id.clone()
    }
}

/// Selectable renditions of the first period, best first.
pub fn variants(mpd: &Mpd) -> Vec<NativeVariant> {
    let period = &mpd.periods[0];
    let kind = main_kind(period);
    let mut reps: Vec<&Representation> = period
        .representations
        .iter()
        .filter(|r| r.kind == kind && !r.protected)
        .collect();
    reps.sort_by(|a, b| b.height.cmp(&a.height).then(b.bandwidth.cmp(&a.bandwidth)));
    reps.iter()
        .map(|r| {
            stream::native_variant(
                variant_id(r),
                r.height,
                r.width,
                r.bandwidth,
                kind == Kind::Audio,
            )
        })
        .collect()
}

pub fn check(mpd: &Mpd) -> Result<(), EngineError> {
    if mpd.dynamic {
        return Err(EngineError::unsupported("live stream"));
    }
    let kind = main_kind(&mpd.periods[0]);
    let main: Vec<&Representation> = mpd.periods[0]
        .representations
        .iter()
        .filter(|r| r.kind == kind)
        .collect();
    if main.is_empty() {
        return Err(EngineError::unsupported(
            "MPD has no audio or video representations",
        ));
    }
    if main.iter().all(|r| r.protected) {
        return Err(EngineError::unsupported(
            "DRM-protected stream (ContentProtection)",
        ));
    }
    Ok(())
}

fn expand(template: &str, rep: &Representation, number: u64, time: u64) -> String {
    let mut out = String::with_capacity(template.len() + 16);
    let mut rest = template;
    while let Some(i) = rest.find('$') {
        out.push_str(&rest[..i]);
        let after = &rest[i + 1..];
        let Some(j) = after.find('$') else {
            out.push_str(&rest[i..]);
            return out;
        };
        let ident = &after[..j];
        rest = &after[j + 1..];
        if ident.is_empty() {
            out.push('$');
            continue;
        }
        let (name, fmt) = match ident.split_once('%') {
            Some((n, f)) => (n, Some(f)),
            None => (ident, None),
        };
        let value: Option<u64> = match name {
            "Number" => Some(number),
            "Time" => Some(time),
            "Bandwidth" => Some(rep.bandwidth),
            _ => None,
        };
        match (name, value) {
            ("RepresentationID", _) => out.push_str(&rep.id),
            (_, Some(v)) => {
                let width = fmt
                    .and_then(|f| {
                        f.trim_end_matches(['d', 'i', 'u'])
                            .trim_start_matches('0')
                            .parse::<usize>()
                            .ok()
                    })
                    .unwrap_or(0);
                out.push_str(&format!("{v:0width$}"));
            }
            _ => {
                out.push('$');
                out.push_str(ident);
                out.push('$');
            }
        }
    }
    out.push_str(rest);
    out
}

fn join(base: &Url, s: &str) -> Result<Url, EngineError> {
    base.join(s)
        .map_err(|e| EngineError::unsupported(format!("bad segment URL \"{s}\": {e}")))
}

/// Segments of one representation in one period. `Single` addressing needs the resource size, so it is
/// resolved separately by [plan].
fn template_segments(
    rep: &Representation,
    t: &Template,
    period_duration: Option<f64>,
) -> Result<(Option<Resource>, Vec<MediaSegment>), EngineError> {
    let media = t
        .media
        .as_deref()
        .ok_or_else(|| EngineError::unsupported("SegmentTemplate without media"))?;
    let init = match &t.initialization {
        Some(i) => Some(Resource {
            url: join(&rep.base, &expand(i, rep, t.start_number, 0))?,
            range: None,
            key: None,
        }),
        None => None,
    };
    let ts = t.timescale as f64;
    let mut out = Vec::new();
    if let Some(timeline) = &t.timeline {
        let period_end =
            period_duration.map(|d| t.presentation_time_offset + (d * ts).round() as u64);
        let mut time = 0u64;
        let mut number = t.start_number;
        for (i, &(start, d, r)) in timeline.iter().enumerate() {
            if let Some(s) = start {
                time = s;
            }
            if d == 0 {
                continue;
            }
            let repeats = if r >= 0 {
                r as u64
            } else {
                let end = timeline
                    .get(i + 1)
                    .and_then(|n| n.0)
                    .or(period_end)
                    .ok_or_else(|| {
                        EngineError::unsupported(
                            "open-ended SegmentTimeline without a period duration",
                        )
                    })?;
                end.saturating_sub(time).div_ceil(d).saturating_sub(1)
            };
            for _ in 0..=repeats {
                if out.len() as u64 >= MAX_SEGMENTS {
                    return Err(EngineError::unsupported("too many segments"));
                }
                out.push(MediaSegment {
                    res: Resource {
                        url: join(&rep.base, &expand(media, rep, number, time))?,
                        range: None,
                        key: None,
                    },
                    init: init.as_ref().map(|_| 0),
                    duration: d as f64 / ts,
                    whole_file: false,
                });
                time += d;
                number += 1;
            }
        }
    } else {
        let d = t.duration.filter(|&d| d > 0).ok_or_else(|| {
            EngineError::unsupported("SegmentTemplate without duration or timeline")
        })?;
        let total =
            period_duration.ok_or_else(|| EngineError::unsupported("unknown period duration"))?;
        let count = ((total * ts / d as f64) - 1e-9).ceil().max(1.0) as u64;
        if count > MAX_SEGMENTS {
            return Err(EngineError::unsupported("too many segments"));
        }
        for k in 0..count {
            let number = t.start_number + k;
            let time = t.presentation_time_offset + k * d;
            let dur = if k + 1 == count {
                total - (k * d) as f64 / ts
            } else {
                d as f64 / ts
            };
            out.push(MediaSegment {
                res: Resource {
                    url: join(&rep.base, &expand(media, rep, number, time))?,
                    range: None,
                    key: None,
                },
                init: init.as_ref().map(|_| 0),
                duration: dur,
                whole_file: false,
            });
        }
    }
    Ok((init, out))
}

async fn resource_size(
    client: &Client,
    req: &RequestCtx,
    url: &Url,
) -> Result<Option<u64>, Failure> {
    let resp = net::get(client, &req.for_url(url), Some((0, None)), None)
        .send()
        .await
        .map_err(|e| net::classify_error(&e))?;
    match resp.status() {
        StatusCode::PARTIAL_CONTENT => Ok(net::content_range(resp.headers()).and_then(|c| c.total)),
        StatusCode::OK => Ok(None),
        _ => Err(net::classify_status(&resp)),
    }
}

async fn track_for(
    client: &Client,
    req: &RequestCtx,
    picks: &[(&Representation, Option<f64>)],
    kind: TrackKind,
) -> Result<TrackPlan, Failure> {
    let mut plan = TrackPlan {
        kind,
        inits: Vec::new(),
        segments: Vec::new(),
    };
    for (rep, period_duration) in picks {
        if rep.protected {
            return Err(Failure::Fatal(EngineError::unsupported(
                "DRM-protected stream (ContentProtection)",
            )));
        }
        let init_index = plan.inits.len();
        match &rep.addressing {
            Addressing::Template(t) => {
                let (init, segs) =
                    template_segments(rep, t, *period_duration).map_err(Failure::Fatal)?;
                let has_init = init.is_some();
                if let Some(i) = init {
                    plan.inits.push(i);
                }
                plan.segments.extend(segs.into_iter().map(|mut s| {
                    s.init = has_init.then_some(init_index);
                    s
                }));
            }
            Addressing::List {
                init,
                segments,
                durations,
            } => {
                let has_init = init.is_some();
                if let Some((url, range)) = init {
                    plan.inits.push(Resource {
                        url: url.clone().unwrap_or_else(|| rep.base.clone()),
                        range: *range,
                        key: None,
                    });
                }
                for ((url, range), d) in segments.iter().zip(durations) {
                    plan.segments.push(MediaSegment {
                        res: Resource {
                            url: url.clone().unwrap_or_else(|| rep.base.clone()),
                            range: *range,
                            key: None,
                        },
                        init: has_init.then_some(init_index),
                        duration: *d,
                        whole_file: false,
                    });
                }
            }
            Addressing::Single => {
                let size = resource_size(client, req, &rep.base).await?;
                let duration = period_duration.unwrap_or(0.0);
                match size {
                    Some(size) if size > 0 => {
                        let chunks = size.div_ceil(WHOLE_FILE_CHUNK);
                        for c in 0..chunks {
                            let off = c * WHOLE_FILE_CHUNK;
                            let len = WHOLE_FILE_CHUNK.min(size - off);
                            plan.segments.push(MediaSegment {
                                res: Resource {
                                    url: rep.base.clone(),
                                    range: Some((off, len)),
                                    key: None,
                                },
                                init: None,
                                duration: duration / chunks as f64,
                                whole_file: false,
                            });
                        }
                    }
                    _ => plan.segments.push(MediaSegment {
                        res: Resource {
                            url: rep.base.clone(),
                            range: None,
                            key: None,
                        },
                        init: None,
                        duration,
                        whole_file: true,
                    }),
                }
            }
        }
    }
    if plan.segments.is_empty() {
        return Err(Failure::Fatal(EngineError::unsupported(
            "representation has no segments",
        )));
    }
    Ok(plan)
}

/// Fetches the MPD and resolves the chosen representation plus the best audio representation.
pub async fn plan(
    client: &Client,
    req: &RequestCtx,
    variant: Option<&str>,
) -> Result<StreamPlan, Failure> {
    let (text, final_url) = stream::fetch_manifest(client, req, &req.url).await?;
    let mpd = parse(&text, &final_url).map_err(Failure::Fatal)?;
    check(&mpd).map_err(Failure::Fatal)?;
    let first = &mpd.periods[0];
    let kind = main_kind(first);
    let chosen = variant
        .and_then(|id| {
            first
                .representations
                .iter()
                .find(|r| r.kind == kind && variant_id(r) == id)
        })
        .or_else(|| {
            first
                .representations
                .iter()
                .filter(|r| r.kind == kind && !r.protected)
                .max_by(|a, b| a.height.cmp(&b.height).then(a.bandwidth.cmp(&b.bandwidth)))
        })
        .ok_or_else(|| Failure::Fatal(EngineError::unsupported("no playable representation")))?;
    let mut main_picks = Vec::new();
    let mut audio_picks = Vec::new();
    for period in &mpd.periods {
        let same_kind: Vec<&Representation> = period
            .representations
            .iter()
            .filter(|r| r.kind == kind)
            .collect();
        let pick = same_kind
            .iter()
            .find(|r| r.id == chosen.id)
            .or_else(|| {
                same_kind
                    .iter()
                    .min_by_key(|r| r.bandwidth.abs_diff(chosen.bandwidth))
            })
            .copied();
        if let Some(p) = pick {
            main_picks.push((p, period.duration));
        }
        if kind == Kind::Video
            && let Some(a) = period
                .representations
                .iter()
                .filter(|r| r.kind == Kind::Audio && !r.protected)
                .max_by_key(|r| r.bandwidth)
        {
            audio_picks.push((a, period.duration));
        }
    }
    let container = if chosen.mime.contains("webm") {
        "webm"
    } else {
        "fmp4"
    }
    .to_string();
    let mut tracks = vec![track_for(client, req, &main_picks, TrackKind::Main).await?];
    if !audio_picks.is_empty() && audio_picks.len() == main_picks.len() {
        tracks.push(track_for(client, req, &audio_picks, TrackKind::Audio).await?);
    }
    Ok(StreamPlan { tracks, container })
}

#[cfg(test)]
mod tests {
    use super::*;

    const MPD: &str = r#"<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S">
  <BaseURL>media/</BaseURL>
  <Period>
    <AdaptationSet mimeType="video/mp4" contentType="video">
      <SegmentTemplate media="$RepresentationID$/seg-$Number%03d$.m4s" initialization="$RepresentationID$/init.mp4" duration="4000" timescale="1000" startNumber="1"/>
      <Representation id="v720" bandwidth="2000000" width="1280" height="720"/>
      <Representation id="v1080" bandwidth="5000000" width="1920" height="1080"/>
    </AdaptationSet>
    <AdaptationSet mimeType="audio/mp4" contentType="audio">
      <Representation id="a1" bandwidth="128000">
        <SegmentTemplate media="audio/$Time$.m4s?b=$Bandwidth$" initialization="audio/init.mp4" timescale="48000">
          <SegmentTimeline><S t="0" d="96000" r="3"/><S d="96000" r="-1"/></SegmentTimeline>
        </SegmentTemplate>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>"#;

    #[test]
    fn durations() {
        assert_eq!(parse_duration("PT1H2M3.5S"), Some(3723.5));
        assert_eq!(parse_duration("P1DT1S"), Some(86401.0));
        assert_eq!(parse_duration("PT0S"), Some(0.0));
    }

    #[test]
    fn parse_and_expand() {
        let url = Url::parse("https://cdn.test/show/manifest.mpd?tok=9").unwrap();
        let mpd = parse(MPD, &url).unwrap();
        check(&mpd).unwrap();
        let v = variants(&mpd);
        assert_eq!(
            v.iter().map(|v| v.id.as_str()).collect::<Vec<_>>(),
            ["v1080", "v720"]
        );
        let p = &mpd.periods[0];
        let rep = p.representations.iter().find(|r| r.id == "v720").unwrap();
        let Addressing::Template(t) = &rep.addressing else {
            panic!()
        };
        let (init, segs) = template_segments(rep, t, p.duration).unwrap();
        assert_eq!(
            init.unwrap().url.as_str(),
            "https://cdn.test/show/media/v720/init.mp4"
        );
        assert_eq!(segs.len(), 3);
        assert_eq!(
            segs[2].res.url.as_str(),
            "https://cdn.test/show/media/v720/seg-003.m4s"
        );
        assert!((segs[2].duration - 2.0).abs() < 1e-9);
        let audio = p.representations.iter().find(|r| r.id == "a1").unwrap();
        let Addressing::Template(t) = &audio.addressing else {
            panic!()
        };
        let (_, segs) = template_segments(audio, t, p.duration).unwrap();
        // 4 explicit + open-ended repeat filling 10 s: 5 segments of 2 s.
        assert_eq!(segs.len(), 5);
        assert_eq!(
            segs[1].res.url.as_str(),
            "https://cdn.test/show/media/audio/96000.m4s?b=128000"
        );
    }

    #[test]
    fn expand_identifiers() {
        let rep = Representation {
            id: "r1".into(),
            kind: Kind::Video,
            bandwidth: 42,
            width: 0,
            height: 0,
            mime: String::new(),
            protected: false,
            base: Url::parse("https://x.test/").unwrap(),
            addressing: Addressing::Single,
            adaptation_index: 0,
        };
        assert_eq!(
            expand(
                "$RepresentationID$-$Number%05d$-$Time$-$Bandwidth$-$$",
                &rep,
                7,
                900
            ),
            "r1-00007-900-42-$"
        );
    }

    #[test]
    fn rejects_live_and_drm() {
        let url = Url::parse("https://cdn.test/m.mpd").unwrap();
        let live = MPD.replace("type=\"static\"", "type=\"dynamic\"");
        assert_eq!(
            check(&parse(&live, &url).unwrap()).unwrap_err().message,
            "live stream"
        );
        let drm = MPD.replace(
            "<AdaptationSet mimeType=\"video/mp4\" contentType=\"video\">",
            "<AdaptationSet mimeType=\"video/mp4\" contentType=\"video\"><ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\"/>",
        );
        assert!(check(&parse(&drm, &url).unwrap()).is_err());
    }
}
