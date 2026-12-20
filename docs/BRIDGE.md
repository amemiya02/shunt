# Shunt Bridge

Shunt Bridge is a browser extension that notices downloads in your browser and hands them to the Shunt app on the
same phone, together with the Referer, User-Agent and (optionally) the cookies the site needs. Firefox for Android is
the primary target. Chromium-based Android browsers that run extensions (Edge Canary, Lemur and similar) can load it
with fewer abilities.

Bridge talks to Shunt only by opening a `shunt://add` link. It runs no server, sends nothing over the network, and
Shunt always shows its add sheet so you confirm each download.

Source: [`bridge-extension/`](../bridge-extension). Per-browser API support with sources:
[`bridge-extension/COMPAT.md`](../bridge-extension/COMPAT.md).

## Install

Firefox for Android 142 or later is required (desktop Firefox 140 or later for development).

**Firefox for Android.** Release builds of Firefox install only extensions signed by Mozilla.

- If the extension is listed on addons.mozilla.org, install it from there.
- Otherwise use a Mozilla-signed `.xpi` (see [Signing](#signing) below). Firefox's hidden debug menu offers
  "Install extension from file": open Settings → About Firefox and tap the Firefox logo several times until debug
  options are enabled; the entry then appears in Settings. It accepts signed files only.

The `shunt-bridge-vX.Y.Z.zip` attached to each release on the Releases page is the unsigned package, suitable for
signing and for loading temporarily, not for installing on a release build of Firefox as is.

**For development**, run it on a phone connected over USB (USB debugging on in Android, "Remote debugging via USB" on
in Firefox's settings):

```sh
cd bridge-extension
npx web-ext run -t firefox-android --adb-device <device-id> --firefox-apk org.mozilla.firefox
# org.mozilla.firefox_beta for Beta, org.mozilla.fenix for Nightly
```

**Chromium-based browsers.** Load the unpacked folder or the zip through the browser's extension developer mode.
These browsers cannot block downloads from an extension in Manifest V3, so Bridge falls back to the `downloads` API
where the browser has it, and to the link menu and the popup otherwise.

After installing, open Bridge's popup once (Firefox: menu → Extensions → Shunt Bridge). If it shows **Allow
access**, tap it: Bridge needs access to all sites to see downloads and to read the cookies a download needs. Firefox
for Android has no other place to grant or restore that permission.

## Using it

**Automatic catching** (Firefox). When you tap a download link, Bridge looks at the server's answer before Firefox
does. It hands the download to Shunt and cancels it in the browser when all of these hold:

- catching is on, and the site is not excluded;
- it is a normal page or frame navigation with a `GET` request and a successful response;
- the response is a download: the server marks it as an attachment, or its type is something the browser cannot
  display, or its file name ends in one of your listed extensions (this catches videos and music the browser would
  otherwise play);
- its size is at least your minimum size. Files whose size the server does not announce are always handed over.

Otherwise the browser handles the response as usual.

**The hand-over tab.** Bridge opens a small tab that launches Shunt. Firefox may ask whether it may open the link
in an app; allow it. Once Shunt's sheet appears the tab closes itself. If nothing happens, the tab offers
**Open in Shunt** to try again and **Download in the browser instead** for errors, and you can keep or close it.

**Popup.**

| Control | What it does |
|---|---|
| Catch downloads | Master switch. |
| Send this tab's address | Hands the current page's URL to Shunt (useful for direct file links, stream playlists, magnet pages). |
| Paste a link | Sends the first `http(s)` or `magnet:` link found in the pasted text. |
| Catch downloads on *site* | Per-site switch; turning it off adds the site to the exclusion list. |
| Minimum size | In MB; default 1. `0` hands over everything. |
| Also catch these file types | Extensions that are caught even when the browser could display the file. |
| Include cookies | On by default. See [Privacy](#privacy). |
| Excluded sites | `example.com` also covers its subdomains. |

**Link menu** (desktop Firefox and Chromium browsers that support it; Firefox for Android has no extension menus).
"Download with Shunt" on links, images, video, audio and selected text.

Magnet links never reach extensions: Firefox opens them directly in the app registered for `magnet:`, which is
Shunt.

## Privacy

What Bridge reads, only for a download it hands over:

- the download URL, the page it came from, the file name and size the server announced;
- the `Referer` and `User-Agent` your browser sent with that request;
- when **Include cookies** is on, the cookies the browser holds for the download URL, read through the browser's
  cookies API (in private tabs, from the private cookie store).

Where it goes: into one `shunt://add` link, which the browser passes to Shunt on the same device. Bridge keeps the
link in memory for at most two minutes so the hand-over tab can open it, then forgets it. Cookies are never written
to extension storage, never logged and never sent anywhere else. Extension storage holds only your settings.

In Shunt, request headers (including cookies) are stored with the task, encrypted with AES-256-GCM under a key held
in Android Keystore, so a paused download can resume with the same session.

Firefox asks extensions to declare the data they pass outside the browser. Bridge declares browsing activity
(download and page URLs), website activity (the act of downloading) and website content (cookies and request
headers), because Shunt, although on the same phone, is outside the browser.

Turn **Include cookies** off to send no cookies at all; downloads that require you to be signed in may then fail.

## What Bridge sends

Bridge uses the packed form of the deep-link protocol described in the
[README](../README.md#deep-link-protocol):

```
shunt://add?d=<base64url(UTF-8 JSON), no padding>
{"url": "...", "headers": {"Cookie": "...", "Referer": "...", "User-Agent": "..."}, "page": "...", "filename": "..."}
```

Absent values are left out. Links longer than 32 KiB are not passed: Bridge first drops the cookies (and tells you on
the hand-over tab); if the link is still too long it reports an error instead. Golden test vectors shared with the
app's parser live in
[`bridge-extension/test/fixtures/deeplink-vectors.json`](../bridge-extension/test/fixtures/deeplink-vectors.json).

## Limitations

- Only `GET` navigations are caught. Downloads that need a form `POST` stay in the browser.
- Files generated inside the page (`blob:` and `data:` URLs) cannot be handed over; Bridge says so.
- Downloads a page script fetches itself and saves from memory are invisible to extensions.
- Only unpartitioned cookies are read. A download that relies on partitioned cookies (for example inside a
  third-party frame) may be refused by the server; exclude the site and let the browser download it.
- On Chromium browsers with the `downloads` fallback, the browser may show its own download notification briefly
  before Bridge cancels it.
- The hand-over tab decides that Shunt opened from focus and visibility changes; if the browser reports neither, it
  stays open until you close it.

## Signing

Maintainers produce a signed `.xpi` from the release zip with addons.mozilla.org API credentials:

```sh
cd bridge-extension
npx --yes web-ext@10.10.0 sign --channel unlisted \
  --api-key "$AMO_JWT_ISSUER" --api-secret "$AMO_JWT_SECRET"
```

`--channel listed` submits it for a public listing instead. Mozilla requires the `data_collection_permissions` key
that the manifest already carries. The release workflow does not sign the extension; signing is a manual step.

## Troubleshooting

| Symptom | Check |
|---|---|
| Downloads are not caught | Popup shows **Allow access**? Catching on? Site not excluded? File below the minimum size? |
| The hand-over tab stays open and nothing happens | Shunt installed? Tap **Open in Shunt** and allow Firefox to open the link in an app. |
| Shunt opens but the download fails with an authorisation error | Turn **Include cookies** on, or the page's session has expired: reload the page and try again. |
| "Cookies were left out" | The cookies made the link too long. If the download needs a login, download it in the browser. |
