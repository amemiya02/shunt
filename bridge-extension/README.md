# Shunt Bridge

A WebExtension that hands downloads from the browser to the Shunt Android app through the
`shunt://add?d=…` deep link. Firefox for Android is the primary target; Chromium-based Android browsers that run
extensions are supported as far as their APIs allow.

- User guide, protocol and privacy: [`../docs/BRIDGE.md`](../docs/BRIDGE.md)
- What each browser supports, with sources: [`COMPAT.md`](COMPAT.md)

## Layout

```
manifest.json        MV3 manifest (Gecko event page + Chromium service worker share background.js)
background.js        listeners: webRequest (Gecko), downloads (fallback), context menu, messages
lib/                 pure modules: payload encoding, interception decision, hosts, settings, cookies
popup/               toolbar popup: on/off, send tab / pasted link, per-site switch, rules
handoff/             helper tab that opens the deep link and closes itself afterwards
_locales/            en, zh_CN
test/                node --test suites and golden deep-link vectors
scripts/make-icons.mjs  regenerates icons/icon-*.png from the shapes in icons/icon.svg
```

No bundler and no runtime dependencies: the folder loads unpacked as it is.

## Develop

```sh
npm test              # node --test, Node 22+
npm run lint          # web-ext lint (downloads web-ext on first run)
npm run build         # web-ext build → web-ext-artifacts/shunt-bridge-<version>.zip
```

Load it temporarily in desktop Firefox via `about:debugging` → This Firefox → Load Temporary Add-on → `manifest.json`.
On Firefox for Android, run it from a computer with
`npx web-ext run -t firefox-android --adb-device <id> --firefox-apk org.mozilla.firefox` (use `org.mozilla.fenix` for
Nightly; USB debugging must be on in Android and "Remote debugging via USB" in Firefox's settings).

`test/fixtures/deeplink-vectors.json` holds deep links whose payloads were decoded independently with
`java.util.Base64.getUrlDecoder()`. Kotlin tests for `IntakeParser` can reuse them so both sides stay in step.
