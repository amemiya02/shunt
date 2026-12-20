# Shunt architecture

This document describes how Shunt is put together and why. The Kotlin files in `core/model` and `engine/api`
are the source of truth for every contract mentioned here; their KDoc is normative, this page is the map.

## Planes and modules

Shunt is one Android process with two planes:

- The **control plane** (Kotlin, coroutines + `StateFlow`) decides *what* should transfer: the task list, the
  queue, network and thermal policy, persistence of task rows, notifications, post-processing and the UI.
- The **data plane** (native engines) decides *how* bytes move: connections, segments, pieces, disk writes, and the
  resume state that makes those writes recoverable.

| Module | Package | Role |
|---|---|---|
| `core/model` | `app.shunt.model` | Contracts shared by everything: `DownloadTask`, `TransferSnapshot`, `ProbeResult`, `IntakeRequest`, `ShuntController`, `SettingsStore`, `Updater`, `IntakeParser`, `Links`, and the `Shunt` service locator. |
| `engine/api` | `app.shunt.engine` | The `DownloadEngine` contract, `EngineTaskSpec`, `EngineEvent`, `EngineConfig`, `TorrentExtras`. |
| `engine/http` | `app.shunt.engine.http` | `RustHttpEngine` (Kotlin) over the `shunt_http` Rust crate in `engine/http/rust`, bound with UniFFI and loaded through JNA. HTTP(S), HLS, DASH. |
| `engine/torrent` | `app.shunt.engine.torrent` | BitTorrent on libtorrent via libtorrent4j, plus the local stream server. |
| `core/data` | `app.shunt.data` | Room database of task rows (request headers sealed with AES-GCM under an Android Keystore key); DataStore-backed settings. |
| `core/system` | `app.shunt.system` | `ShuntRuntime` wiring and the `ShuntController` implementation: queue planner, engine routing, execution host, notifications, storage policy, MediaStore publishing, stream remuxer, updater. |
| `core/ui` | `app.shunt.ui` | `ShuntTheme`, semantic colours, tabular numerals. |
| `feature/intake` | `app.shunt.feature.intake` | Intake activity and add sheet ("Smart Probe"), Quick Settings tile, sniffer browser, link refresher. |
| `feature/downloads`, `feature/settings` | `app.shunt.feature.*` | The remaining screens. |
| `app` | `app.shunt` | Application shell: `ShuntApp` hands the concrete engines to `ShuntRuntime.install`; main activity and navigation. |
| `bridge-extension/` | — | Shunt Bridge WebExtension; see [BRIDGE.md](BRIDGE.md). |

Dependencies point inwards: features know `core/model` and `core/ui` and reach the controller through the `Shunt`
service locator; `core/system` knows `engine/api` but no concrete engine; only `app` sees the engines and passes them
to `ShuntRuntime.install`, which fills the locator before any UI runs.

## The UI contract: `ShuntController`

The UI talks to a single interface, `ShuntController`, and only through main-safe calls:

- `tasks: StateFlow<List<DownloadTask>>` — persisted fields, ordered by `queueOrder`.
- `snapshots: StateFlow<Map<String, TransferSnapshot>>` — live telemetry, a new immutable map about every 300 ms
  while anything transfers. Splitting the two keeps Room writes rare while the UI still ticks smoothly; telemetry is
  never persisted.
- `probe`, `enqueue`, `pause`, `resume`, `pauseAll`, `resumeAll`, `remove`, `refreshLink`, `streamUrl`, `peers`,
  `directoryFor`.

Every route into the app (share sheet, `ACTION_VIEW` from browsers, `shunt://add`, the tile, the sniffer) becomes
an `IntakeRequest` through `IntakeParser`, is probed, and is shown in the add sheet. Only the user's confirmation
produces a `NewTaskSpec` and a task.

## The engine contract: `DownloadEngine`

```
accepts(url)            cheap syntactic routing, no I/O
probe(request)          metadata without creating a task
start(spec)             start or resume; idempotent while running; returns once loaded
pause(taskId)           stop and durably persist resume state
remove(spec, delete)    forget; delete partial and state files (and the payload if asked)
updateRequest(spec, r)  hot-swap URL/headers after proving it is the same resource; does not start
snapshots()             telemetry of loaded tasks; polled ~every 300 ms, must be cheap and lock-light
events                  Completed / Failed / NeedsRefresh / MetadataChanged; hot, no replay
configure(config)       global limits, UA, proxy, thermal throttle, torrent settings
flush()                 fsync data and resume state of everything running within ~2 s
```

Notes that shape implementations:

- **Probing must not burn single-use links.** HTTP probes issue `GET` with `Range: bytes=0-` and read only the
  headers. A `HEAD` request is answered differently (or not at all) by many servers, and the ranged `GET` tells
  resumability (`206` / `Accept-Ranges`) in the same round trip.
- **Output naming.** Engines write `<outputPath>.shunt.part` and rename into place only when the payload is complete,
  so a file at its final path is always whole.
- **Streams finish in two steps.** For HLS and DASH, `Completed.artifacts` are the downloaded elementary containers
  (`ts` or `fmp4`). The controller sets the task to `POSTPROCESSING` and remuxes them into the final file.
- **Expired links.** On 401, 403 or 410 mid-transfer an engine keeps every completed byte, emits `NeedsRefresh` and
  waits. `updateRequest` accepts a new request only if it addresses the same resource: equal size, equal
  ETag / Last-Modified where present, otherwise a re-fetched sample of bytes that are already on disk must match.
  The task row records the originating `pageUrl`, which the sniffer reopens in link-refresh mode.

## Resume-state ownership

**The controller owns task rows; each engine owns its bytes and its resume state.** `EngineTaskSpec.stateDir` is a
private directory per task (`filesDir/engine-state/<taskId>`) in which the engine keeps whatever it needs, so `start`
on a task that was interrupted — including by process death — continues where it stopped.

Why not keep segment tables in Room? Only the engine knows which bytes are *durable*. The Rust engine advances a
segment's `written` mark only after the positional write has returned, records progress captured *before*
`fdatasync`, and replaces its versioned control file atomically, so recorded progress never exceeds what is on disk.
Mirroring that into a database across the FFI boundary at fsync granularity would add a second source of truth that
could disagree with the file after a crash. `DownloadTask.downloadedBytes` in Room is therefore a display cache,
updated from snapshots and events; correctness never depends on it. libtorrent's resume data lives in the same
per-task directory for the same reason.

`flush()` exists for the moments the platform gives notice — a job being stopped, a foreground service timing out,
the process being trimmed — and must complete in about two seconds.

## Task lifecycle and queue

`TaskStatus`: `QUEUED`, `RUNNING`, `PAUSED`, `WAITING_NETWORK`, `NEEDS_REFRESH`, `POSTPROCESSING`, `SEEDING`,
`COMPLETED`, `FAILED`.

The queue is planned by a pure function (`QueuePolicy.plan`): given the tasks, the network state, free space and
which tasks the engines currently have loaded, it returns status changes and engine operations. `RUNNING` tasks take
the concurrency slots; `SEEDING` and `POSTPROCESSING` do not. Being pure, the planner is unit-tested without Android.

Network policy comes from a `ConnectivityManager` callback: connectivity, metered-ness and (API 29+) whether
background data is blocked. Wi-Fi-only tasks and "pause on metered" move tasks to `WAITING_NETWORK` rather than
failing them. A thermal monitor switches `EngineConfig.thermalThrottle` on at `THERMAL_STATUS_SEVERE`, which halves
connection counts and stretches flush intervals.

## Background execution

Transfers must survive the user leaving the app. The execution host picks, in order:

1. **Android 14+ (API 34): a user-initiated data transfer (UIDT) job** — `JobInfo.Builder.setUserInitiated(true)`,
   with the ongoing notification attached through `JobService.setNotification`.
2. **Android 8–13, or when Android 14+ refuses the job:** a `dataSync` foreground service showing the same
   notification. (A UIDT job can only be scheduled while the app is visible, so a request that arrives while Shunt is
   in the background falls back.)

A partial wake lock and a Wi-Fi lock are held only while bytes actually move. When the host is about to be stopped,
it calls `flush()` on every engine first.

Why UIDT first: it is the mechanism Android designed for long transfers the user explicitly asked for. It is not
subject to the `dataSync` foreground-service time limit that Android 15 introduced (six hours per 24 hours), and the
system shows it to the user as a running transfer rather than as an unexplained foreground service.

## Data plane decisions

**Rust for HTTP, HLS and DASH.** The hot path (socket → buffer → positional write → fsync) stays outside the JVM heap
and garbage collector. tokio gives cheap concurrent connections; rustls gives the same TLS behaviour on every Android
version instead of whatever the device's provider does; reqwest provides proxies including SOCKS5. All engine logic
is plain Rust behind a thin UniFFI surface, so `cargo test` exercises segmentation, stealing, resume and playlist
parsing on the host without a device.

**Dynamic work stealing.** A download starts with an even split into at most *n* segments (4 KiB-aligned). A
connection that runs out of work takes an unowned unfinished segment if there is one, otherwise the tail of the
segment that would finish last; the steal shrinks the victim's end under the victim's lock, so no byte is ever
fetched twice. The number of live connections adapts — it backs off when the server pushes back and grows again
after a quiet period.

**HTTP/1.1, several connections.** Servers and CDNs commonly shape bandwidth per connection, which is what
segmenting exploits. HTTP/2 and HTTP/3 multiplex all requests over one connection and therefore one congestion
window, so they would turn *n* segments back into one stream. The engine uses HTTP/1.1 for transfers on purpose.

**HLS and DASH scope.** HLS: VOD media playlists, plain AES-128 segment encryption; `SAMPLE-AES` and other key
systems are refused as DRM. DASH: static MPDs with `SegmentTemplate` (`$Number$`, `$Time$` with `SegmentTimeline`),
`SegmentList`, `SegmentBase` or plain `BaseURL`.

**Remuxing with `MediaExtractor` + `MediaMuxer`, not FFmpeg.** Stream segments are stream-copied into MP4 on the
device: one video and one audio track, timestamps rebased to zero and stitched across discontinuities, AAC from
MPEG-TS given a proper `AudioSpecificConfig`, rotation carried over. FFmpeg would handle more codecs and containers,
but it means cross-compiling a large C code base for three ABIs, several megabytes per ABI in the APK, and codec
licensing questions; the platform muxer is already on every device. The cost is accepted and documented: no
transcoding, MP4 output only, codecs MP4/MediaMuxer cannot take make post-processing fail.

**libtorrent via libtorrent4j.** A BitTorrent implementation is a project of its own; libtorrent is the mature
choice and libtorrent4j ships it for Android. One session is created lazily and stopped shortly after the last
torrent and probe are gone, so DHT and port mapping do not keep the radio awake. Disk I/O uses libtorrent's POSIX
back end: the memory-mapped default gets apps killed for memory and misbehaves on FUSE-backed shared storage.
Play-while-downloading combines sequential piece picking (first and last pieces first, for container headers and
indexes) with a local HTTP server on `127.0.0.1` that serves Range requests and blocks until missing pieces arrive.

## Storage

The storage policy chooses the root from permissions. With all-files access engines write directly to
`Download/Shunt` (or the user's chosen root). Without it they write to app-specific external storage and finished
files are published through MediaStore (API 29+), after which the private copy is removed.

The private path is not only a permission fallback. On Android 11+ shared storage is mediated by a FUSE daemon and
all-files access does not change that — it grants permission, not a faster path. An app's own `Android/data`
directory is exempt from FUSE, so the engines' many small positional writes and fsyncs run at native speed there.
Publishing costs one sequential copy at the end.

## Intake and the Bridge extension

`IntakeParser` understands `ACTION_SEND`, `ACTION_PROCESS_TEXT`, `ACTION_VIEW` with header extras in the conventions
browsers use for external downloaders, the clipboard action, and `shunt://add` deep links in a packed (base64url
JSON) and a plain query form. The protocol is specified in the [README](../README.md#deep-link-protocol).

Shunt Bridge hands downloads over **through the deep link only**, never through a local HTTP daemon:

- Android does not let an app start a user-visible transfer from the background. A UIDT job can only be scheduled
  while the app is visible, and background starts of foreground services are restricted since Android 12. A deep
  link brings Shunt's add sheet to the front, which is exactly the visible moment the platform requires.
- A listening socket would be reachable by every app on the device and by web pages through the loopback interface,
  and would need its own authentication. An intent needs none of that.
- The user sees and confirms every download in Shunt's sheet; nothing starts silently.

## Updates and distribution

Shunt is distributed as GitHub release assets: per-ABI APKs (`arm64-v8a`, `armeabi-v7a`, `x86_64`) and a universal
APK, signed with one release key, with `SHA256SUMS.txt`. The in-app updater looks for a newer release, prefers the APK
for the device's primary ABI, and installs it only if its signing certificate matches the installed app.
[Obtainium](OBTAINIUM.md) can track the same releases.

Release builds are produced by CI from source: the Rust engine is compiled with cargo-ndk on the runner and no native
binaries are committed to the repository. libtorrent4j's Android libraries are the one prebuilt native component; they
come from Maven Central as declared dependencies.
