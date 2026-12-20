<p align="center">
  <img src="docs/assets/icon.svg" width="112" height="112" alt="Shunt icon">
</p>

<h1 align="center">Shunt</h1>

<p align="center">
  <b>An open-source download manager for Android.</b><br>
  Segmented HTTP, HLS / DASH, and BitTorrent — one queue, native engines, no ads, no accounts, no tracking.
</p>

<p align="center">
  <a href="https://github.com/amemiya02/shunt/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/amemiya02/shunt?style=flat-square&color=0B4F6C"></a>
  <a href="https://github.com/amemiya02/shunt/actions/workflows/ci.yml"><img alt="CI" src="https://img.shields.io/github/actions/workflow/status/amemiya02/shunt/ci.yml?branch=main&style=flat-square&label=CI"></a>
  <a href="https://github.com/amemiya02/shunt/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/amemiya02/shunt/total?style=flat-square&color=0B4F6C"></a>
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/github/license/amemiya02/shunt?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.5-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
  <img alt="Rust" src="https://img.shields.io/badge/Rust-engine-B7410E?style=flat-square&logo=rust&logoColor=white">
</p>

<p align="center">
  <b>English</b> · <a href="README.zh-CN.md">简体中文</a>
</p>

<p align="center">
  <img src="docs/screenshots/en/transfers.png" width="24%" alt="Active transfers">
  <img src="docs/screenshots/en/detail.png" width="24%" alt="Task details with live segments and speed graph">
  <img src="docs/screenshots/en/probe.png" width="24%" alt="Add sheet probing a link">
  <img src="docs/screenshots/en/completed.png" width="24%" alt="Completed downloads">
</p>

## Why Shunt

- **Fast where the server allows it.** Up to 32 connections per file with time-based work stealing, so one slow
  connection never holds up the last few percent.
- **Downloads that survive.** Pause, lose the network, get killed by the system or reboot the phone: the transfer
  picks up from the byte it stopped at. When a signed link expires, Shunt keeps what it has and continues from a
  fresh link once it has verified that it is the same file.
- **One app for three protocols.** HTTP(S) files, unencrypted HLS / DASH streams remuxed to MP4 on the device, and
  magnet links / `.torrent` files with play-while-downloading.
- **Careful with your credentials.** Cookies and auth headers are encrypted at rest and are only ever sent to the
  origin they came from — never replayed to a redirect target or a CDN.
- **Native where it matters.** A Rust engine moves HTTP bytes, libtorrent handles BitTorrent, and a Kotlin control
  plane with a Material 3 interface (dynamic colour, tablets and foldables) sits on top.
- **Yours.** GPL-3.0, distributed through GitHub releases, no analytics, no ads, no account.

## Get it

Download the latest APK from the [Releases page](https://github.com/amemiya02/shunt/releases/latest) — `arm64-v8a` suits
almost every current phone, `universal` works everywhere — or let [Obtainium](docs/OBTAINIUM.md) track releases and
install updates for you. Shunt needs Android 8.0 or later. The app follows your system language (English and
Simplified Chinese); on Android 13+ you can also pick a language for Shunt alone in the system settings.

## Features

**HTTP(S) downloads**
- Segmented downloads over several connections with dynamic work stealing: a connection that runs out of work takes
  over the tail of the segment that would otherwise finish last, so one slow connection does not hold up the end.
- Interrupted downloads (paused, network lost, app killed, phone restarted) continue from where they stopped. Each
  engine keeps its own resume state per task, and partial files are written as `<name>.shunt.part` until complete.
- Expired links: when a server answers 401, 403 or 410 mid-transfer, the task stops in **Needs refresh** with its bytes
  kept. Supply a new link (or let the sniffer reopen the original page and catch one); Shunt checks that it points at
  the same file — size, ETag / Last-Modified, or a re-fetched sample of bytes already on disk — before it continues.
- Probing never burns single-use links: Shunt reads only the response headers of a `GET` with `Range: bytes=0-`.
- Per-task connection count, global download and upload limits, custom User-Agent, HTTP or SOCKS5 proxy.
- Optional checksum verification against a `sha256:` or `md5:` value you supply; Shunt also records the SHA-256 it
  computes for finished files.

**Streams**
- HLS and DASH without DRM: pick a rendition, download the segments, and get a regular MP4 remuxed on the device.

**BitTorrent**
- Magnet links and `.torrent` files, choice of files inside a torrent, DHT, peer list, optional seeding.
- Play while downloading: sequential mode with first/last-piece priority, and a local HTTP stream on `127.0.0.1`
  with Range support that any video player can open while pieces are still arriving.

**Getting links into Shunt**
- Share sheet and "selected text" menu from any app.
- External downloader: browsers and apps that offer "open with" for downloads hand Shunt the URL together with its
  cookies, Referer and User-Agent when they provide them.
- Quick Settings tile and launcher shortcut that pick up links from the clipboard.
- [Shunt Bridge](docs/BRIDGE.md), a browser extension (Firefox for Android first) that catches downloads in the browser
  and hands them over with the site's cookies.
- A built-in sniffer: a browser screen that lists the media and file requests a page makes.

Every route ends in the same add sheet, which probes the link and shows name, size, resumability, stream renditions
or the torrent file tree before you start.

**Running in the background**
- On Android 14 and later, transfers run as a *user-initiated data transfer* job with a progress notification; on
  Android 8–13 (and when Android 14+ refuses the job) a `dataSync` foreground service takes that role.
- Queue with a concurrency limit, Wi-Fi-only tasks, automatic pause when the network becomes metered, and waiting for
  connectivity instead of failing.

**Everything else**
- Category folders (Video, Audio, Archives, Apps, Docs, Images, Torrents, Other).
- Light, dark and AMOLED-black themes, dynamic colour on Android 12+.
- English and Simplified Chinese.
- Update check against the repository's GitHub releases; an update is installed only if its signing certificate
  matches the installed app.

## Limitations

- **No DRM.** Widevine, PlayReady and FairPlay protected streams cannot be downloaded, and that will not change.
  HLS with plain AES-128 segment encryption is not DRM and works; SAMPLE-AES and other key systems are refused.
- **On-demand streams only.** HLS media playlists must be VOD and DASH manifests static; live streams are not
  recorded.
- **HTTP/1.1 multi-connection by design.** Segmentation opens several independent HTTP/1.1 connections. HTTP/2 and
  HTTP/3 multiplex every request over one connection, which defeats the point of segmenting, so the engine does not
  use them for transfers.
- **The sniffer is a WebView.** It sees what the page requests, but not media assembled in memory (`blob:` URLs and
  Media Source Extensions players) and not DRM streams. Pages may also behave differently than in a full browser.
- **No LAN / remote-control mode yet.**
- **Remuxing uses Android's `MediaExtractor` + `MediaMuxer`, not FFmpeg.** It copies streams without transcoding, keeps
  one video and one audio track, and writes MP4. Codecs that MediaMuxer cannot put into MP4 make post-processing fail.
- **Torrent native code comes from Maven.** libtorrent4j's prebuilt Android libraries are pulled from Maven Central;
  everything else, including the Rust engine, is built from source.

## Architecture

```mermaid
flowchart TB
  subgraph Intake["Ways in"]
    share["Share sheet / text selection"]
    view["External-downloader intent"]
    tile["Clipboard tile / shortcut"]
    bridge["Shunt Bridge extension<br/>shunt://add"]
  end

  app[":app<br/>application shell, navigation"]
  intake[":feature:intake<br/>add sheet, sniffer"]
  downloads[":feature:downloads"]
  settingsUi[":feature:settings"]
  ui[":core:ui<br/>theme"]
  model[":core:model<br/>contracts: tasks, telemetry, intake, controller"]
  system[":core:system<br/>ShuntController, queue policy, execution host,<br/>notifications, storage, remuxer, updater"]
  data[":core:data<br/>Room task rows, settings store"]
  api[":engine:api<br/>DownloadEngine contract"]
  http[":engine:http<br/>RustHttpEngine"]
  rust["engine/http/rust<br/>shunt_http crate (UniFFI)"]
  torrent[":engine:torrent<br/>libtorrent4j + local stream server"]

  share & view & tile & bridge --> intake
  app --> intake & downloads & settingsUi
  app --> system
  intake & downloads & settingsUi --> ui
  intake & downloads & settingsUi --> model
  system --> data
  system --> api
  http --> api
  torrent --> api
  http -->|JNA| rust
  app --> http & torrent
```

The UI talks to exactly one interface, `ShuntController`. The controller owns the queue, the task rows in Room and
every policy decision; engines own the bytes on disk and their resume state. [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
explains the contracts and why each decision was made.

## Build from source

Requirements:

| Tool | Version |
|---|---|
| JDK | 21 |
| Android SDK | platform `android-37.2`, build-tools `36.0.0` |
| Android NDK | `29.0.14206865` |
| Rust | stable, with `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android` |
| cargo-ndk | `4.1.2` |
| Node.js (extension only) | 22 or later |

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"

# 1. Native HTTP engine: tests on the host, then engine/http/src/main/jniLibs/<abi>/libshunt_http.so
(cd engine/http/rust && cargo test --locked)
engine/http/build-native.sh

# 2. App
./gradlew testDebugUnitTest assembleDebug        # app/build/outputs/apk/debug/

# 3. Browser extension
(cd bridge-extension && npm test && npm run lint)
```

The UniFFI Kotlin bindings are checked in, so building does not need `uniffi-bindgen`. Gradle needs JDK 21: if your
default `java` is another version, set `org.gradle.java.home` in `~/.gradle/gradle.properties`. Release builds read
their signing key from environment variables; see [CONTRIBUTING.md](CONTRIBUTING.md#releases).

## Deep-link protocol

Any app, script or extension can hand a download to Shunt by opening one of these URIs. Shunt shows its add sheet;
nothing is downloaded until the user confirms.

**Packed form** (used by Shunt Bridge):

```
shunt://add?d=<base64url(UTF-8 JSON), no padding>
```

```json
{
  "url": "https://cdn.example.com/files/app-release.apk",
  "headers": { "Cookie": "session=…", "Referer": "https://example.com/downloads", "User-Agent": "Mozilla/5.0 …" },
  "page": "https://example.com/downloads",
  "filename": "app-release.apk"
}
```

| Field | Required | Meaning |
|---|---|---|
| `url` | yes | `http://`, `https://` or `magnet:` URI. Anything else is ignored. |
| `headers` | no | Object of string values sent with every request of the download. Names are case-insensitive. `Cookie`, `Referer`, `User-Agent` and `Authorization` are the usual ones. |
| `page` | no | The web page the link came from. Used to refresh an expired link; defaults to `headers.Referer`. |
| `filename` | no | Suggested file name. |

Omit fields you do not have rather than sending `null`. Keep the whole URI reasonably short (Shunt Bridge caps it at
32 KiB and drops the cookies first when it would be longer).

**Plain form**, convenient from shell scripts:

```
shunt://add?url=<enc>&referer=<enc>&cookie=<enc>&ua=<enc>&filename=<enc>&page=<enc>
```

Every value is percent-encoded; only `url` is required. Example with `adb`:

```sh
adb shell am start -a android.intent.action.VIEW \
  -d "'shunt://add?url=https%3A%2F%2Fexample.com%2Ffile.zip&filename=file.zip'"
```

## Storage

Shunt picks the download location from the permissions you grant:

- **With "All files access"** (`MANAGE_EXTERNAL_STORAGE`, Android 11+; the storage permission on Android 8–10),
  engines write straight into `Download/Shunt` — or another folder you choose — with category sub-folders unless
  you turn categories off.
- **Without it**, engines write into Shunt's app-specific folder (`Android/data/app.shunt/files/downloads`). On
  Android 10 and later each finished file is then published through MediaStore into `Download/Shunt/…`, after which
  the private copy is deleted; on Android 8–9 it stays in the app-specific folder.

What this means for speed: on Android 11 and later, shared storage is served through a FUSE file system, and
all-files access only grants *permission* to use plain file paths there — every read and write still goes through
FUSE. The app-specific folder is the exception: Android bypasses FUSE for an app's own `Android/data` directory, so
writes there run at native file-system speed (some Android 12+ devices enable FUSE passthrough, which narrows the
gap). The private mode costs one extra copy when a file is published. Files left in the app-specific folder are not
visible to other apps and are deleted when Shunt is uninstalled.

## Keeping transfers alive on aggressive ROMs

Android's own rules are honoured through the user-initiated job and foreground service above, but several vendors
(Xiaomi HyperOS/MIUI, OPPO ColorOS / realme UI / OnePlus OxygenOS, vivo OriginOS/Funtouch, Huawei EMUI/HarmonyOS,
Samsung One UI to a lesser degree) add their own process killers. If long downloads stop when the screen is off:

1. Set Shunt's battery usage to **Unrestricted** / **No restrictions** (Settings → Apps → Shunt → Battery).
2. Allow **Autostart** / **Auto-launch** / **Run in background** where the ROM has such a switch.
3. Lock Shunt in the recent-apps screen (long-press its card → lock) on ROMs that clear unlocked apps.
4. On Samsung, keep Shunt out of "Sleeping apps" and "Deep sleeping apps".

[dontkillmyapp.com](https://dontkillmyapp.com/) has step-by-step instructions per vendor. Engines checkpoint resume
state as they go and flush it when Android signals that the transfer is about to be stopped, so a killed transfer
continues from its last durable checkpoint the next time it runs.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Licence

Shunt is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License
as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
See [LICENSE](LICENSE).
