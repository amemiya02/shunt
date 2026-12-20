mod common;

use std::time::Duration;

use aes::cipher::{BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
use common::*;
use shunt_http::{NativeErrorCode, NativeEvent, NativeHttpEngine, NativeTaskKind};

const MIB: usize = 1 << 20;

fn encrypt(key: &[u8; 16], iv: &[u8; 16], plain: &[u8]) -> Vec<u8> {
    cbc::Encryptor::<aes::Aes128>::new(key.into(), iv.into()).encrypt_padded_vec::<Pkcs7>(plain)
}

fn seq_iv(seq: u64) -> [u8; 16] {
    let mut iv = [0u8; 16];
    iv[8..].copy_from_slice(&seq.to_be_bytes());
    iv
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn completed(ev: NativeEvent) -> (Vec<String>, i64, String) {
    match ev {
        NativeEvent::Completed {
            artifacts,
            total_bytes,
            container,
            sha256,
            ..
        } => {
            assert!(sha256.is_none());
            (artifacts, total_bytes, container)
        }
        other => panic!("expected Completed, got {other:?}"),
    }
}

/// HLS master with two variants and a separate audio rendition. Video: fMP4 with an EXT-X-MAP init
/// section, AES-128 with an explicit IV for the first key and media-sequence IVs for the second.
/// Audio: unencrypted, one file addressed with EXT-X-BYTERANGE (including the map).
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn hls_aes128_fmp4_with_audio_rendition() {
    let server = Server::start().await;
    let key1 = [0x11u8; 16];
    let key2 = [0x22u8; 16];
    let explicit_iv: [u8; 16] = core::array::from_fn(|i| i as u8);
    server.put(
        "/keys/k1",
        FileEntry::typed(key1.to_vec(), "application/octet-stream"),
    );
    server.put(
        "/keys/k2",
        FileEntry::typed(key2.to_vec(), "application/octet-stream"),
    );

    let init = {
        let mut v = b"\0\0\0\x18ftypisom".to_vec();
        v.extend(data(900, 50));
        v
    };
    server.put(
        "/v/hi/init.mp4",
        FileEntry::typed(init.clone(), "video/mp4"),
    );
    let media_seq = 10u64;
    let mut expected_video = init.clone();
    let mut playlist = String::from("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n");
    playlist.push_str(&format!(
        "#EXT-X-MEDIA-SEQUENCE:{media_seq}\n#EXT-X-MAP:URI=\"init.mp4\"\n"
    ));
    playlist.push_str(&format!(
        "#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k1\",IV=0x{}\n",
        hex(&explicit_iv)
    ));
    for i in 0..8u64 {
        if i == 4 {
            playlist.push_str("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://ignored.invalid/../keys/k2\"\n");
        }
        let plain = data(40_000 + (i as usize) * 7_001, 100 + i);
        expected_video.extend_from_slice(&plain);
        let enc = if i < 4 {
            encrypt(&key1, &explicit_iv, &plain)
        } else {
            encrypt(&key2, &seq_iv(media_seq + i), &plain)
        };
        server.put(
            &format!("/v/hi/seg{i}.m4s"),
            FileEntry::typed(enc, "video/iso.segment"),
        );
        playlist.push_str(&format!("#EXTINF:4.0,\nseg{i}.m4s\n"));
    }
    playlist.push_str("#EXT-X-ENDLIST\n");
    // Second key URI must resolve on the test server: rewrite the placeholder host.
    let playlist = playlist.replace(
        "https://ignored.invalid/../keys/k2",
        &server.url("/keys/k2"),
    );
    server.put(
        "/v/hi/index.m3u8",
        FileEntry::typed(playlist.into_bytes(), "application/vnd.apple.mpegurl"),
    );
    server.put(
        "/v/lo/index.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXTINF:4,\nx.ts\n#EXT-X-ENDLIST\n".to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );

    let audio_init = data(300, 60);
    let audio_parts: Vec<Vec<u8>> = (0..5)
        .map(|i| data(9_000 + i * 113, 70 + i as u64))
        .collect();
    let mut audio_file = audio_init.clone();
    let mut audio_playlist = format!(
        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:URI=\"audio.mp4\",BYTERANGE=\"{}@0\"\n",
        audio_init.len()
    );
    for (i, part) in audio_parts.iter().enumerate() {
        if i == 0 {
            audio_playlist.push_str(&format!(
                "#EXTINF:4.0,\n#EXT-X-BYTERANGE:{}@{}\naudio.mp4\n",
                part.len(),
                audio_file.len()
            ));
        } else {
            audio_playlist.push_str(&format!(
                "#EXTINF:4.0,\n#EXT-X-BYTERANGE:{}\naudio.mp4\n",
                part.len()
            ));
        }
        audio_file.extend_from_slice(part);
    }
    audio_playlist.push_str("#EXT-X-ENDLIST\n");
    server.put(
        "/v/aud/audio.mp4",
        FileEntry::typed(audio_file.clone(), "audio/mp4"),
    );
    server.put(
        "/v/aud/index.m3u8",
        FileEntry::typed(audio_playlist.into_bytes(), "application/vnd.apple.mpegurl"),
    );

    let master = "#EXTM3U\n\
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Main\",DEFAULT=YES,AUTOSELECT=YES,URI=\"aud/index.m3u8\"\n\
#EXT-X-STREAM-INF:BANDWIDTH=640000,RESOLUTION=640x360,CODECS=\"avc1.4d401e,mp4a.40.2\",AUDIO=\"a\"\n\
lo/index.m3u8\n\
#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720,CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"a\"\n\
hi/index.m3u8\n";
    server.put(
        "/v/master.m3u8",
        FileEntry::typed(master.as_bytes().to_vec(), "application/vnd.apple.mpegurl"),
    );

    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let probe = engine
        .probe(request(server.url("/v/master.m3u8")))
        .await
        .unwrap();
    assert_eq!(probe.kind, NativeTaskKind::Hls);
    assert_eq!(probe.total_bytes, -1);
    assert_eq!(probe.file_name, "master.mp4");
    assert_eq!(probe.variants.len(), 2);
    assert_eq!(probe.variants[0].height, 720);
    assert_eq!(probe.variants[0].label, "720p · 2.4 Mbps");
    let best = probe.variants[0].id.clone();

    let dir = scratch("hls");
    let mut spec = spec(
        "hls",
        NativeTaskKind::Hls,
        probe.request.url.clone(),
        &dir,
        3,
    );
    spec.variant_id = Some(best);
    engine.start(spec.clone()).await.unwrap();
    let (artifacts, total, container) =
        completed(terminal(&engine, "hls", Duration::from_secs(30)).await);
    assert_eq!(container, "fmp4");
    assert_eq!(
        artifacts,
        vec![
            format!("{}.shunt.part", spec.output_path),
            format!("{}.shunt.part.audio", spec.output_path)
        ]
    );
    let video = std::fs::read(&artifacts[0]).unwrap();
    assert_eq!(video.len(), expected_video.len());
    assert!(video == expected_video, "video artifact differs");
    let audio = std::fs::read(&artifacts[1]).unwrap();
    assert!(audio == audio_file, "audio artifact differs");
    assert_eq!(total as usize, video.len() + audio.len());
    assert!(
        !std::path::Path::new(&spec.output_path).exists(),
        "stream artifacts must not be renamed"
    );

    // A second start of a finished stream reports completion again without downloading.
    let served = server.served();
    engine.start(spec.clone()).await.unwrap();
    let (again, _, _) = completed(terminal(&engine, "hls", Duration::from_secs(10)).await);
    assert_eq!(again, artifacts);
    assert_eq!(server.served(), served);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn hls_live_and_drm_are_unsupported() {
    let server = Server::start().await;
    server.put(
        "/live.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\na.ts\n".to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );
    server.put(
        "/drm.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://k\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST\n".to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    for path in ["/live.m3u8", "/drm.m3u8"] {
        let err = engine.probe(request(server.url(path))).await.unwrap_err();
        let shunt_http::NativeError::Failure { code, .. } = err;
        assert_eq!(code, NativeErrorCode::Unsupported, "{path}");
    }
    let dir = scratch("live");
    engine
        .start(spec(
            "live",
            NativeTaskKind::Hls,
            server.url("/live.m3u8"),
            &dir,
            2,
        ))
        .await
        .unwrap();
    match terminal(&engine, "live", Duration::from_secs(10)).await {
        NativeEvent::Failed { code, message, .. } => {
            assert_eq!(code, NativeErrorCode::Unsupported);
            assert_eq!(message, "live stream");
        }
        other => panic!("{other:?}"),
    }
}

/// DASH: video via SegmentTemplate `$RepresentationID$` / `$Number%03d$` with a fixed duration, audio via
/// SegmentTimeline and `$Time$` / `$Bandwidth$`.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn dash_segment_template_video_and_timeline_audio() {
    let server = Server::start().await;
    let mpd = r#"<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT20S" minBufferTime="PT2S">
  <Period id="p0">
    <AdaptationSet contentType="video" mimeType="video/mp4" segmentAlignment="true">
      <SegmentTemplate timescale="90000" duration="360000" startNumber="1"
        media="video/$RepresentationID$/$Number%03d$.m4s" initialization="video/$RepresentationID$/init.mp4"/>
      <Representation id="v360" bandwidth="800000" width="640" height="360" codecs="avc1.4d401e"/>
      <Representation id="v720" bandwidth="2500000" width="1280" height="720" codecs="avc1.4d401f"/>
    </AdaptationSet>
    <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
      <Representation id="a64" bandwidth="64000" codecs="mp4a.40.2">
        <SegmentTemplate timescale="48000" media="audio/$Bandwidth$/$Time$.m4s" initialization="audio/$Bandwidth$/init.mp4">
          <SegmentTimeline><S t="0" d="192000" r="2"/><S d="192000" r="-1"/></SegmentTimeline>
        </SegmentTemplate>
      </Representation>
      <Representation id="a128" bandwidth="128000" codecs="mp4a.40.2">
        <SegmentTemplate timescale="48000" media="audio/$Bandwidth$/$Time$.m4s" initialization="audio/$Bandwidth$/init.mp4">
          <SegmentTimeline><S t="0" d="192000" r="2"/><S d="192000" r="-1"/></SegmentTimeline>
        </SegmentTemplate>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>"#;
    server.put(
        "/show/manifest.mpd",
        FileEntry::typed(mpd.as_bytes().to_vec(), "application/dash+xml"),
    );
    let mut expected_video = Vec::new();
    let vinit = data(700, 1);
    server.put(
        "/show/video/v720/init.mp4",
        FileEntry::typed(vinit.clone(), "video/mp4"),
    );
    expected_video.extend_from_slice(&vinit);
    for n in 1..=5u64 {
        let seg = data(30_000 + n as usize * 1_000, 10 + n);
        server.put(
            &format!("/show/video/v720/{n:03}.m4s"),
            FileEntry::typed(seg.clone(), "video/iso.segment"),
        );
        expected_video.extend_from_slice(&seg);
    }
    let mut expected_audio = Vec::new();
    let ainit = data(200, 2);
    server.put(
        "/show/audio/128000/init.mp4",
        FileEntry::typed(ainit.clone(), "audio/mp4"),
    );
    expected_audio.extend_from_slice(&ainit);
    for k in 0..5u64 {
        let seg = data(5_000 + k as usize * 10, 30 + k);
        server.put(
            &format!("/show/audio/128000/{}.m4s", k * 192_000),
            FileEntry::typed(seg.clone(), "audio/iso.segment"),
        );
        expected_audio.extend_from_slice(&seg);
    }

    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let probe = engine
        .probe(request(server.url("/show/manifest.mpd")))
        .await
        .unwrap();
    assert_eq!(probe.kind, NativeTaskKind::Dash);
    assert_eq!(
        probe
            .variants
            .iter()
            .map(|v| v.id.as_str())
            .collect::<Vec<_>>(),
        ["v720", "v360"]
    );
    assert_eq!(probe.file_name, "manifest.mp4");

    let dir = scratch("dash");
    let mut spec = spec(
        "dash",
        NativeTaskKind::Dash,
        probe.request.url.clone(),
        &dir,
        4,
    );
    spec.variant_id = Some("v720".into());
    engine.start(spec.clone()).await.unwrap();
    let (artifacts, total, container) =
        completed(terminal(&engine, "dash", Duration::from_secs(30)).await);
    assert_eq!(container, "fmp4");
    assert_eq!(artifacts.len(), 2);
    assert!(
        std::fs::read(&artifacts[0]).unwrap() == expected_video,
        "video artifact differs"
    );
    assert!(
        std::fs::read(&artifacts[1]).unwrap() == expected_audio,
        "audio artifact differs"
    );
    assert_eq!(total as usize, expected_video.len() + expected_audio.len());
}

/// Segment-level resume: a killed engine continues after the last durable segment.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn hls_resume_after_kill() {
    let server = Server::start().await;
    let mut playlist = String::from("#EXTM3U\n#EXT-X-TARGETDURATION:2\n");
    let mut expected = Vec::new();
    for i in 0..40u64 {
        let seg = data(64 * 1024, 500 + i);
        expected.extend_from_slice(&seg);
        server.put(&format!("/r/{i}.ts"), FileEntry::typed(seg, "video/mp2t"));
        playlist.push_str(&format!("#EXTINF:2.0,\n{i}.ts\n"));
    }
    playlist.push_str("#EXT-X-ENDLIST\n");
    server.put(
        "/r/index.m3u8",
        FileEntry::typed(playlist.into_bytes(), "application/vnd.apple.mpegurl"),
    );
    server.policy(|req, _| {
        if req.path.ends_with(".ts") {
            Decision::Serve {
                rate: Some(256 * 1024),
            }
        } else {
            Decision::Serve { rate: None }
        }
    });

    let dir = scratch("hls-resume");
    let spec = spec(
        "hlsr",
        NativeTaskKind::Hls,
        server.url("/r/index.m3u8"),
        &dir,
        2,
    );
    {
        let engine = NativeHttpEngine::with_tuning(fast_tuning());
        engine.start(spec.clone()).await.unwrap();
        wait_progress(&engine, "hlsr", Duration::from_secs(20), |s| {
            s.pieces
                .as_ref()
                .is_some_and(|p| p.iter().filter(|&&b| b == 1).count() >= 12)
        })
        .await;
        tokio::time::sleep(Duration::from_millis(700)).await;
    }
    let served_before = server.served();
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    engine.start(spec.clone()).await.unwrap();
    let (artifacts, _, container) =
        completed(terminal(&engine, "hlsr", Duration::from_secs(40)).await);
    assert_eq!(container, "ts");
    assert!(
        std::fs::read(&artifacts[0]).unwrap() == expected,
        "resumed artifact differs"
    );
    let second = server.served() - served_before;
    assert!(
        second < (32 * 64 * 1024) as u64,
        "second run fetched {second} bytes"
    );
}

/// The page's playlist redirects to a CDN (another origin). Relative URIs resolve against the CDN's
/// playlist URL, but Cookie / Authorization only reach the original origin: its key and segment get
/// them, the CDN's playlists, key and segments never do.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn hls_credentials_stay_on_the_original_origin() {
    let site = Server::start().await;
    let cdn = Server::start().await;
    let key_site = [0x31u8; 16];
    let key_cdn = [0x42u8; 16];
    let (iv1, iv2) = (seq_iv(1), seq_iv(2));
    site.put(
        "/keys/a",
        FileEntry::typed(key_site.to_vec(), "application/octet-stream"),
    );
    cdn.put(
        "/hls/keys/b",
        FileEntry::typed(key_cdn.to_vec(), "application/octet-stream"),
    );
    let plain: Vec<Vec<u8>> = (0..3)
        .map(|i| data(30_000 + i * 1_001, 900 + i as u64))
        .collect();
    cdn.put(
        "/hls/v/s0.ts",
        FileEntry::typed(encrypt(&key_site, &iv1, &plain[0]), "video/mp2t"),
    );
    site.put(
        "/media/s1.ts",
        FileEntry::typed(encrypt(&key_site, &iv1, &plain[1]), "video/mp2t"),
    );
    cdn.put(
        "/hls/v/s2.ts",
        FileEntry::typed(encrypt(&key_cdn, &iv2, &plain[2]), "video/mp2t"),
    );
    let media = format!(
        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n\
#EXT-X-KEY:METHOD=AES-128,URI=\"{}\",IV=0x{}\n#EXTINF:4,\ns0.ts\n#EXTINF:4,\n{}\n\
#EXT-X-KEY:METHOD=AES-128,URI=\"../keys/b\",IV=0x{}\n#EXTINF:4,\ns2.ts\n#EXT-X-ENDLIST\n",
        site.url("/keys/a"),
        hex(&iv1),
        site.url("/media/s1.ts"),
        hex(&iv2)
    );
    cdn.put(
        "/hls/v/index.m3u8",
        FileEntry::typed(media.into_bytes(), "application/vnd.apple.mpegurl"),
    );
    cdn.put(
        "/hls/master.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\nv/index.m3u8\n"
                .to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );
    let master = cdn.url("/hls/master.m3u8");
    site.policy(move |req, _| {
        if req.headers.get("cookie").map(String::as_str) != Some("session=secret") {
            Decision::Status(403)
        } else if req.path == "/show/master.m3u8" {
            Decision::Redirect(master.clone())
        } else {
            Decision::Serve { rate: None }
        }
    });
    let referer = "https://page.example/show";
    let original = request_with(
        site.url("/show/master.m3u8"),
        &[
            ("Cookie", "session=secret"),
            ("Authorization", "Bearer token"),
            ("Referer", referer),
        ],
    );

    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let probe = engine.probe(original.clone()).await.unwrap();
    assert_eq!(probe.kind, NativeTaskKind::Hls);
    assert_eq!(probe.request, original);
    let dir = scratch("hls-creds");
    let mut spec = spec("hlsc", NativeTaskKind::Hls, String::new(), &dir, 3);
    spec.request = probe.request.clone();
    spec.variant_id = Some(probe.variants[0].id.clone());
    engine.start(spec.clone()).await.unwrap();
    let (artifacts, _, container) =
        completed(terminal(&engine, "hlsc", Duration::from_secs(30)).await);
    assert_eq!(container, "ts");
    assert!(
        std::fs::read(&artifacts[0]).unwrap() == plain.concat(),
        "artifact differs"
    );

    let cdn_seen = seen(&cdn);
    for path in [
        "/hls/master.m3u8",
        "/hls/v/index.m3u8",
        "/hls/keys/b",
        "/hls/v/s0.ts",
        "/hls/v/s2.ts",
    ] {
        assert!(
            cdn_seen.iter().any(|r| r.path == path),
            "{path} not fetched"
        );
    }
    for r in &cdn_seen {
        assert!(!r.headers.contains_key("cookie"), "cookie leaked: {r:?}");
        assert!(
            !r.headers.contains_key("authorization"),
            "authorization leaked: {r:?}"
        );
        assert_eq!(r.headers.get("referer").map(String::as_str), Some(referer));
    }
    let site_seen = seen(&site);
    for path in ["/show/master.m3u8", "/keys/a", "/media/s1.ts"] {
        assert!(
            site_seen.iter().any(|r| r.path == path),
            "{path} not fetched"
        );
    }
    for r in &site_seen {
        assert_eq!(
            r.headers.get("authorization").map(String::as_str),
            Some("Bearer token"),
            "{r:?}"
        );
    }
}

/// A segment whose body never ends (or whose byte range is huge) is not buffered without bound: the task
/// fails with UNSUPPORTED once it passes the in-memory limit.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn oversized_segment_fails_instead_of_filling_memory() {
    let server = Server::start().await;
    server.put(
        "/cap/small.ts",
        FileEntry::typed(data(10_000, 1), "video/mp2t"),
    );
    server.put(
        "/cap/endless.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nsmall.ts\n#EXTINF:4,\nbig.ts\n#EXT-X-ENDLIST\n"
                .to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );
    server.put(
        "/cap/huge-range.m3u8",
        FileEntry::typed(
            b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n#EXT-X-BYTERANGE:100000000@0\nsmall.ts\n#EXT-X-ENDLIST\n"
                .to_vec(),
            "application/vnd.apple.mpegurl",
        ),
    );
    server.policy(|req, _| {
        if req.path == "/cap/big.ts" {
            Decision::Endless
        } else {
            Decision::Serve { rate: None }
        }
    });
    let limit = shunt_http::stream_task::SEGMENT_BUFFER_LIMIT;
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    for (id, path) in [
        ("endless", "/cap/endless.m3u8"),
        ("huge", "/cap/huge-range.m3u8"),
    ] {
        let dir = scratch(id);
        engine
            .start(spec(id, NativeTaskKind::Hls, server.url(path), &dir, 2))
            .await
            .unwrap();
        match terminal(&engine, id, Duration::from_secs(30)).await {
            NativeEvent::Failed { code, message, .. } => {
                assert_eq!(code, NativeErrorCode::Unsupported, "{id}: {message}");
                assert_eq!(message, "media segment larger than 64 MiB", "{id}");
            }
            other => panic!("{id}: expected UNSUPPORTED, got {other:?}"),
        }
    }
    server.abort_all();
    let big: Vec<_> = seen(&server)
        .into_iter()
        .filter(|r| r.path == "/cap/big.ts")
        .collect();
    assert_eq!(big.len(), 1, "an oversized segment is not retried");
    assert!(
        server.served() < limit + (32 << 20),
        "served {} bytes",
        server.served()
    );
}

/// A DASH single-file representation on a server without range support has no known size: it is
/// streamed to disk, so even a file above the in-memory segment limit downloads.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn dash_single_file_of_unknown_size_streams_to_disk() {
    let server = Server::start().await;
    server
        .state
        .ignore_range
        .store(true, std::sync::atomic::Ordering::SeqCst);
    let mpd = r#"<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT2S">
  <Period>
    <AdaptationSet contentType="video" mimeType="video/mp4">
      <Representation id="v" bandwidth="9000000" width="1920" height="1080" codecs="avc1.640028">
        <BaseURL>video.mp4</BaseURL>
      </Representation>
    </AdaptationSet>
    <AdaptationSet contentType="audio" mimeType="audio/mp4">
      <Representation id="a" bandwidth="128000" codecs="mp4a.40.2">
        <BaseURL>audio.mp4</BaseURL>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>"#;
    server.put(
        "/single/manifest.mpd",
        FileEntry::typed(mpd.as_bytes().to_vec(), "application/dash+xml"),
    );
    let limit = shunt_http::stream_task::SEGMENT_BUFFER_LIMIT as usize;
    let video = data(limit + 3 * MIB + 4097, 21);
    let audio = data(MIB + 5, 22);
    server.put(
        "/single/video.mp4",
        FileEntry::typed(video.clone(), "video/mp4"),
    );
    server.put(
        "/single/audio.mp4",
        FileEntry::typed(audio.clone(), "audio/mp4"),
    );

    let dir = scratch("dash-single");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    engine
        .start(spec(
            "single",
            NativeTaskKind::Dash,
            server.url("/single/manifest.mpd"),
            &dir,
            2,
        ))
        .await
        .unwrap();
    let (artifacts, total, container) =
        completed(terminal(&engine, "single", Duration::from_secs(60)).await);
    assert_eq!(container, "fmp4");
    assert_eq!(total as usize, video.len() + audio.len());
    assert!(
        std::fs::read(&artifacts[0]).unwrap() == video,
        "video differs"
    );
    assert!(
        std::fs::read(&artifacts[1]).unwrap() == audio,
        "audio differs"
    );
}
