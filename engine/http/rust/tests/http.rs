mod common;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use common::*;
use shunt_http::{
    NativeErrorCode, NativeEvent, NativeHttpEngine, NativeRefreshOutcome, NativeTaskKind,
};

const MIB: usize = 1 << 20;

fn completed_sha(ev: &NativeEvent) -> (String, Vec<String>) {
    match ev {
        NativeEvent::Completed {
            sha256, artifacts, ..
        } => (sha256.clone().unwrap(), artifacts.clone()),
        other => panic!("expected Completed, got {other:?}"),
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn probe_reads_headers_only_and_resolves_name() {
    let server = Server::start().await;
    let body = data(8 * MIB, 1);
    let mut entry = FileEntry::new(body);
    entry.content_disposition =
        Some("attachment; filename=\"fallback.bin\"; filename*=UTF-8''r%C3%A9sum%C3%A9.pdf".into());
    entry.content_type = "application/pdf".into();
    server.put("/files/real", entry);
    server.policy(|req, _| {
        if req.path == "/go" {
            Decision::Redirect("/files/real?sig=1".into())
        } else {
            Decision::Serve { rate: None }
        }
    });

    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let r = engine.probe(request(server.url("/go"))).await.unwrap();
    assert_eq!(r.kind, NativeTaskKind::Http);
    assert_eq!(r.total_bytes, (8 * MIB) as i64);
    assert!(r.resumable);
    assert_eq!(r.file_name, "résumé.pdf");
    assert_eq!(r.etag.as_deref(), Some("\"v1\""));
    assert_eq!(r.mime_type.as_deref(), Some("application/pdf"));
    assert_eq!(
        r.request.url,
        server.url("/go"),
        "the task keeps the original URL"
    );
    let reqs = server.state.requests.lock().unwrap().clone();
    let real: Vec<_> = reqs.iter().filter(|q| q.path == "/files/real").collect();
    assert_eq!(real.len(), 1);
    assert_eq!(
        real[0].headers.get("range").map(String::as_str),
        Some("bytes=0-")
    );
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert!(
        server.served() < (4 * MIB) as u64,
        "probe drained {} bytes",
        server.served()
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn throttled_tail_is_stolen_and_file_is_identical() {
    let server = Server::start().await;
    let body = data(8 * MIB, 2);
    let expected = sha256_hex(&body);
    server.put("/big.bin", FileEntry::new(body));
    let throttled = Arc::new(AtomicBool::new(false));
    let t = throttled.clone();
    server.policy(move |req, _| match req.range {
        Some((start, _)) if start >= (6 * MIB) as u64 && !t.swap(true, Ordering::SeqCst) => {
            Decision::Serve {
                rate: Some(128 * 1024),
            }
        }
        _ => Decision::Serve {
            rate: Some(8 * MIB as u64),
        },
    });

    let dir = scratch("steal");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "steal",
        NativeTaskKind::Http,
        server.url("/big.bin"),
        &dir,
        4,
    );
    let started = Instant::now();
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "steal", Duration::from_secs(30)).await;
    let elapsed = started.elapsed();
    let (sha, artifacts) = completed_sha(&ev);
    assert_eq!(sha, expected);
    assert_eq!(artifacts, vec![spec.output_path.clone()]);
    assert_eq!(
        common::sha256_hex(&std::fs::read(&spec.output_path).unwrap()),
        expected
    );
    assert!(!std::path::Path::new(&format!("{}.shunt.part", spec.output_path)).exists());
    let stats = engine.engine().stats("steal").unwrap();
    assert!(stats.steals >= 1, "no steal happened: {stats:?}");
    assert!(throttled.load(Ordering::SeqCst));
    // Without stealing the 2 MiB tail at 128 KiB/s alone would take 16 s.
    assert!(elapsed < Duration::from_secs(8), "took {elapsed:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn killed_engine_resumes_to_identical_file() {
    let server = Server::start().await;
    let body = data(16 * MIB, 3);
    let expected = sha256_hex(&body);
    server.put("/kill.bin", FileEntry::new(body));
    server.policy(|_, _| Decision::Serve {
        rate: Some(MIB as u64),
    });

    let dir = scratch("kill");
    let spec = spec(
        "kill",
        NativeTaskKind::Http,
        server.url("/kill.bin"),
        &dir,
        4,
    );
    {
        let engine = NativeHttpEngine::with_tuning(fast_tuning());
        engine.start(spec.clone()).await.unwrap();
        wait_progress(&engine, "kill", Duration::from_secs(20), |s| {
            s.downloaded_bytes > (6 * MIB) as i64
        })
        .await;
        tokio::time::sleep(Duration::from_millis(700)).await;
        // Dropped without pause: no final checkpoint, in-flight buffers are lost.
    }
    tokio::time::sleep(Duration::from_millis(300)).await;
    let served_before = server.served();
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "kill", Duration::from_secs(40)).await;
    let (sha, _) = completed_sha(&ev);
    assert_eq!(sha, expected);
    assert_eq!(
        sha256_hex(&std::fs::read(&spec.output_path).unwrap()),
        expected
    );
    let stats = engine.engine().stats("kill").unwrap();
    assert!(
        stats.resumed_from >= (4 * MIB) as u64,
        "resumed from {}",
        stats.resumed_from
    );
    let second_run = server.served() - served_before;
    assert!(
        second_run < (13 * MIB) as u64,
        "second run re-downloaded {second_run} bytes"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn forbidden_mid_transfer_needs_refresh_then_new_url_completes() {
    let server = Server::start().await;
    let body = data(8 * MIB, 4);
    let expected = sha256_hex(&body);
    server.put("/f.bin", FileEntry::new(body));
    server.put("/other.bin", FileEntry::new(data(3 * MIB, 99)));
    let revoked: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let r = revoked.clone();
    server.policy(move |req, _| {
        let token = req.query.get("t").cloned().unwrap_or_default();
        if r.lock().unwrap().contains(&token) {
            Decision::Status(403)
        } else {
            Decision::Serve {
                rate: Some(MIB as u64),
            }
        }
    });

    let dir = scratch("refresh");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let mut spec = spec(
        "refresh",
        NativeTaskKind::Http,
        server.url("/f.bin?t=a"),
        &dir,
        2,
    );
    engine.start(spec.clone()).await.unwrap();
    wait_progress(&engine, "refresh", Duration::from_secs(20), |s| {
        s.downloaded_bytes > (2 * MIB) as i64
    })
    .await;
    revoked.lock().unwrap().push("a".into());
    server.abort_all();
    let ev = terminal(&engine, "refresh", Duration::from_secs(20)).await;
    assert_eq!(
        ev,
        NativeEvent::NeedsRefresh {
            task_id: "refresh".into(),
            http_status: 403
        }
    );
    assert!(!engine.engine().is_loaded("refresh"));

    let other = engine
        .update_request(spec.clone(), request(server.url("/other.bin?t=b")))
        .await
        .unwrap();
    assert!(
        matches!(other, NativeRefreshOutcome::Mismatch { .. }),
        "{other:?}"
    );
    let still_dead = engine
        .update_request(spec.clone(), request(server.url("/f.bin?t=a")))
        .await;
    assert!(still_dead.unwrap_err().to_string().contains("LinkExpired"));
    let ok = engine
        .update_request(spec.clone(), request(server.url("/f.bin?t=b")))
        .await
        .unwrap();
    assert_eq!(ok, NativeRefreshOutcome::Accepted);

    let served_before = server.served();
    spec.request = request(server.url("/f.bin?t=b"));
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "refresh", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    assert!(
        server.served() - served_before < (7 * MIB) as u64,
        "completed bytes were not kept"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn update_request_without_validators_compares_a_sample() {
    let server = Server::start().await;
    let body = data(6 * MIB, 5);
    let mut same = FileEntry::new(body.clone());
    same.etag = None;
    same.last_modified = None;
    server.put("/a.bin", same.clone());
    server.put("/mirror.bin", same);
    let mut changed = body.clone();
    changed[100] ^= 0xff;
    let mut different = FileEntry::new(changed);
    different.etag = None;
    different.last_modified = None;
    server.put("/different.bin", different);
    server.policy(|_, _| Decision::Serve {
        rate: Some(MIB as u64),
    });

    let dir = scratch("sample");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "sample",
        NativeTaskKind::Http,
        server.url("/a.bin"),
        &dir,
        2,
    );
    engine.start(spec.clone()).await.unwrap();
    wait_progress(&engine, "sample", Duration::from_secs(20), |s| {
        s.downloaded_bytes > MIB as i64
    })
    .await;
    tokio::time::sleep(Duration::from_millis(600)).await;
    engine.pause("sample".into()).await.unwrap();
    assert!(!engine.engine().is_loaded("sample"));

    let diff = engine
        .update_request(spec.clone(), request(server.url("/different.bin")))
        .await
        .unwrap();
    assert_eq!(
        diff,
        NativeRefreshOutcome::Mismatch {
            reason: "content of the new link differs".into()
        }
    );
    let ok = engine
        .update_request(spec.clone(), request(server.url("/mirror.bin")))
        .await
        .unwrap();
    assert_eq!(ok, NativeRefreshOutcome::Accepted);

    let mut resumed = spec.clone();
    resumed.request = request(server.url("/mirror.bin"));
    engine.start(resumed).await.unwrap();
    let ev = terminal(&engine, "sample", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, sha256_hex(&body));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn changed_etag_fails_with_file_changed() {
    let server = Server::start().await;
    server.put("/c.bin", FileEntry::new(data(8 * MIB, 6)));
    server.policy(|_, _| Decision::Serve {
        rate: Some(MIB as u64),
    });

    let dir = scratch("changed");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "changed",
        NativeTaskKind::Http,
        server.url("/c.bin"),
        &dir,
        2,
    );
    engine.start(spec).await.unwrap();
    wait_progress(&engine, "changed", Duration::from_secs(20), |s| {
        s.downloaded_bytes > MIB as i64
    })
    .await;
    let mut v2 = FileEntry::new(data(8 * MIB, 7));
    v2.etag = Some("\"v2\"".into());
    v2.last_modified = Some("Thu, 02 Jan 2025 00:00:00 GMT".into());
    server.put("/c.bin", v2);
    server.abort_all();
    match terminal(&engine, "changed", Duration::from_secs(20)).await {
        NativeEvent::Failed { code, .. } => assert_eq!(code, NativeErrorCode::FileChanged),
        other => panic!("expected FILE_CHANGED, got {other:?}"),
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn server_ignoring_range_downloads_as_single_stream() {
    let server = Server::start().await;
    let body = data(3 * MIB + 123, 8);
    let expected = sha256_hex(&body);
    server.put("/plain.bin", FileEntry::new(body));
    server.state.ignore_range.store(true, Ordering::SeqCst);

    let dir = scratch("single");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let probe = engine
        .probe(request(server.url("/plain.bin")))
        .await
        .unwrap();
    assert!(!probe.resumable);
    let spec = spec(
        "single",
        NativeTaskKind::Http,
        server.url("/plain.bin"),
        &dir,
        8,
    );
    engine.start(spec).await.unwrap();
    let ev = terminal(&engine, "single", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    let stats = engine.engine().stats("single").unwrap();
    assert!(stats.single_stream);
    assert_eq!(stats.peak_connections, 1);
    assert_eq!(
        server.state.requests.lock().unwrap().len(),
        2,
        "probe + one download request"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn refused_extra_connections_reduce_concurrency() {
    let server = Server::start().await;
    let body = data(8 * MIB, 9);
    let expected = sha256_hex(&body);
    server.put("/limited.bin", FileEntry::new(body));
    server.state.max_concurrent.store(2, Ordering::SeqCst);
    server.policy(|_, _| Decision::Serve {
        rate: Some(2 * MIB as u64),
    });

    let dir = scratch("limited");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "limited",
        NativeTaskKind::Http,
        server.url("/limited.bin"),
        &dir,
        8,
    );
    engine.start(spec).await.unwrap();
    let ev = terminal(&engine, "limited", Duration::from_secs(40)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    let stats = engine.engine().stats("limited").unwrap();
    assert!(stats.min_cap <= 2, "cap never dropped: {stats:?}");
    assert!(server.state.peak.load(Ordering::SeqCst) <= 2);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pause_persists_and_resume_continues() {
    let server = Server::start().await;
    let body = data(6 * MIB, 10);
    let expected = sha256_hex(&body);
    server.put("/p.bin", FileEntry::new(body));
    server.policy(|_, _| Decision::Serve {
        rate: Some(MIB as u64),
    });

    let dir = scratch("pause");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec("pause", NativeTaskKind::Http, server.url("/p.bin"), &dir, 3);
    engine.start(spec.clone()).await.unwrap();
    engine.start(spec.clone()).await.unwrap();
    wait_progress(&engine, "pause", Duration::from_secs(20), |s| {
        s.downloaded_bytes > MIB as i64 && s.connections > 0
    })
    .await;
    let snap = engine
        .snapshots()
        .into_iter()
        .find(|s| s.task_id == "pause")
        .unwrap();
    assert_eq!(snap.total_bytes, (6 * MIB) as i64);
    assert!(!snap.segments.is_empty());
    engine.flush().await.unwrap();
    engine.pause("pause".into()).await.unwrap();
    assert!(engine.snapshots().iter().all(|s| s.task_id != "pause"));
    let served_before = server.served();
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "pause", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    assert!(server.served() - served_before < (5 * MIB) as u64);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn remove_deletes_partial_state() {
    let server = Server::start().await;
    server.put("/r.bin", FileEntry::new(data(4 * MIB, 11)));
    server.policy(|_, _| Decision::Serve {
        rate: Some(MIB as u64),
    });
    let dir = scratch("remove");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "remove",
        NativeTaskKind::Http,
        server.url("/r.bin"),
        &dir,
        2,
    );
    engine.start(spec.clone()).await.unwrap();
    wait_progress(&engine, "remove", Duration::from_secs(20), |s| {
        s.downloaded_bytes > 0
    })
    .await;
    tokio::time::sleep(Duration::from_millis(700)).await;
    engine.remove(spec.clone(), true).await.unwrap();
    assert!(!engine.engine().is_loaded("remove"));
    assert!(!std::path::Path::new(&format!("{}.shunt.part", spec.output_path)).exists());
    let state_files = std::fs::read_dir(&spec.state_dir)
        .map(|d| d.count())
        .unwrap_or(0);
    assert_eq!(state_files, 0);
}

/// The first site redirects to a CDN on another origin with a short-lived signed URL. Cookie and
/// Authorization must reach only the first site, on the probe and on every segment connection, and a
/// resume after the signed URL expired must work because each connection starts from the original URL.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn redirect_to_another_origin_never_carries_credentials() {
    let site = Server::start().await;
    let cdn = Server::start().await;
    let body = data(6 * MIB, 12);
    let expected = sha256_hex(&body);
    cdn.put("/cdn/movie.bin", FileEntry::new(body));
    let generation = Arc::new(AtomicU64::new(1));
    let g = generation.clone();
    cdn.policy(move |req, _| {
        let current = g.load(Ordering::SeqCst).to_string();
        if req.query.get("sig") == Some(&current) {
            Decision::Serve {
                rate: Some(MIB as u64),
            }
        } else {
            Decision::Status(403)
        }
    });
    let g = generation.clone();
    let target = cdn.url("/cdn/movie.bin");
    site.policy(move |req, _| {
        if req.path == "/download"
            && req.headers.get("cookie").map(String::as_str) == Some("session=secret")
        {
            Decision::Redirect(format!("{target}?sig={}", g.load(Ordering::SeqCst)))
        } else {
            Decision::Status(403)
        }
    });
    let referer = "https://page.example/watch";
    let original = request_with(
        site.url("/download"),
        &[
            ("Cookie", "session=secret"),
            ("Authorization", "Bearer token"),
            ("Referer", referer),
        ],
    );

    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let probe = engine.probe(original.clone()).await.unwrap();
    assert_eq!(probe.request, original);
    assert_eq!(probe.file_name, "movie.bin");
    assert_eq!(probe.total_bytes, (6 * MIB) as i64);
    assert!(probe.resumable);

    let dir = scratch("redirect-creds");
    let mut spec = spec("redir", NativeTaskKind::Http, String::new(), &dir, 3);
    spec.request = probe.request.clone();
    spec.total_bytes = probe.total_bytes;
    spec.etag = probe.etag.clone();
    spec.last_modified = probe.last_modified.clone();
    engine.start(spec.clone()).await.unwrap();
    wait_progress(&engine, "redir", Duration::from_secs(20), |s| {
        s.downloaded_bytes > (3 * MIB / 2) as i64
    })
    .await;
    engine.pause("redir".into()).await.unwrap();

    // The signed CDN URL of the first run is dead now; refresh validation and resume both start over at
    // the first site and get a fresh one.
    generation.store(2, Ordering::SeqCst);
    let check = engine
        .update_request(spec.clone(), original.clone())
        .await
        .unwrap();
    assert_eq!(check, NativeRefreshOutcome::Accepted);
    let served_before = cdn.served();
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "redir", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    assert!(
        cdn.served() - served_before < (5 * MIB) as u64,
        "resume did not keep the downloaded bytes"
    );

    let cdn_seen = seen(&cdn);
    let site_seen = seen(&site);
    assert!(cdn_seen.len() >= 4, "{} CDN requests", cdn_seen.len());
    for r in &cdn_seen {
        assert!(!r.headers.contains_key("cookie"), "cookie leaked: {r:?}");
        assert!(
            !r.headers.contains_key("authorization"),
            "authorization leaked: {r:?}"
        );
        assert_eq!(
            r.headers.get("referer").map(String::as_str),
            Some(referer),
            "{r:?}"
        );
    }
    assert!(
        cdn_seen
            .iter()
            .any(|r| r.query.get("sig").map(String::as_str) == Some("2"))
    );
    for r in &site_seen {
        assert_eq!(r.path, "/download");
        assert_eq!(
            r.headers.get("authorization").map(String::as_str),
            Some("Bearer token")
        );
    }
    assert_eq!(
        site_seen.len(),
        cdn_seen.len(),
        "every connection must start at the original URL"
    );
}

/// The controller may call `start` for a task whose file was already moved into place (state dropped,
/// completion not yet recorded). With a matching known size it is reported, not downloaded again.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn finished_file_without_state_is_reported_instead_of_downloaded() {
    let server = Server::start().await;
    let body = data(3 * MIB + 17, 13);
    let expected = sha256_hex(&body);
    let len = body.len() as i64;
    server.put("/done.bin", FileEntry::new(body));

    let dir = scratch("done");
    let engine = NativeHttpEngine::with_tuning(fast_tuning());
    let spec = spec(
        "done",
        NativeTaskKind::Http,
        server.url("/done.bin"),
        &dir,
        2,
    );
    engine.start(spec.clone()).await.unwrap();
    let ev = terminal(&engine, "done", Duration::from_secs(30)).await;
    assert_eq!(completed_sha(&ev).0, expected);
    assert!(!std::path::Path::new(&format!("{}.shunt.part", spec.output_path)).exists());

    let requests_before = seen(&server).len();
    let mut known = spec.clone();
    known.total_bytes = len;
    engine.start(known).await.unwrap();
    let (sha, artifacts) = completed_sha(&terminal(&engine, "done", Duration::from_secs(10)).await);
    assert_eq!(sha, expected);
    assert_eq!(artifacts, vec![spec.output_path.clone()]);
    assert_eq!(
        seen(&server).len(),
        requests_before,
        "nothing may be fetched"
    );
    assert_eq!(
        sha256_hex(&std::fs::read(&spec.output_path).unwrap()),
        expected
    );

    // Unknown or different size: downloaded again as before.
    for total in [-1, len + 1] {
        let served = server.served();
        let mut other = spec.clone();
        other.total_bytes = total;
        engine.start(other).await.unwrap();
        let ev = terminal(&engine, "done", Duration::from_secs(30)).await;
        assert_eq!(completed_sha(&ev).0, expected);
        assert!(server.served() - served >= len as u64, "total {total}");
    }
}
