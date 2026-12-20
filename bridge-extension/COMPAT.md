# Shunt Bridge — browser compatibility notes

Source: MDN [browser-compat-data](https://github.com/mdn/browser-compat-data), files
`webextensions/api/{webRequest,downloads,cookies,menus,tabs,action,permissions,storage,runtime}.json` and
`webextensions/manifest/{permissions,background,browser_specific_settings,host_permissions,action}.json`,
fetched from the `main` branch on 2026-12-20 (latest release at that time: v8.1.14, 2026-12-17).
"mirror" in BCD means Firefox for Android follows desktop Firefox.

Chromium-based Android browsers with extension support (Edge Canary, Lemur and similar) are not tracked by BCD.
Bridge therefore detects every optional capability at runtime instead of assuming it.

## What each browser offers Bridge

| Capability | Firefox for Android | Firefox desktop | Chrome desktop (MV3) | How Bridge uses it |
|---|---|---|---|---|
| `webRequest.onHeadersReceived` | 48 | 45 | 17 | Sees response headers of page and frame navigations. |
| Blocking `webRequest` (`webRequestBlocking`) in Manifest V3 | yes (mirror of 48; Firefox kept blocking webRequest in MV3) | 48 | **no** — MV3 allows it only for policy-installed extensions | Primary interception: cancel the navigation and hand the URL over. Used only when `runtime.getBrowserInfo` exists (Gecko). |
| Promise returned from a blocking listener | yes (async listeners since 52) | yes | no | The listener awaits settings and the tab lookup before deciding. |
| `RequestFilter.types` with unknown values | **throws** | ignored since 78 | throws | Bridge only passes `main_frame` and `sub_frame`. |
| `onHeadersReceived` details `cookieStoreId`, `incognito`, `frameAncestors`, `thirdParty`, `ip`, `fromCache` | **not supported** | yes | partly | Not used. The cookie store is found through `cookies.getAllCookieStores()` instead. |
| `onHeadersReceived` details `originUrl`, `documentUrl` | yes (mirror) | 48 / 54 | no | Page the download came from (site exclusion, `page` field, Referer fallback). |
| `webRequest.onSendHeaders` with `requestHeaders` | 48 | 45 | ≤58 | Reads the `Referer` and `User-Agent` the browser really sent. The `Cookie` request header is never read. |
| `downloads.onCreated` / `cancel` / `erase` | **removed in 79** | 47 / 48 | 22 | Fallback interception where blocking webRequest is unavailable (Chromium), and a second net on desktop Firefox. |
| `downloads.DownloadItem.byExtensionId` | — | always `undefined` | yes | Bridge does not rely on it; "download in the browser" uses its own bypass list. |
| `cookies.getAll` | 48 | 45 | 6 | Builds the `Cookie` header for the download URL (only when "Include cookies" is on). |
| `cookies.getAll` `partitionKey` | yes (mirror of 94) | 94 | 119 | Not used: only unpartitioned cookies are sent (see limitations). |
| `cookies.getAllCookieStores` + `CookieStore.tabIds` | 48 / mirror | 45 / 52 | 6 | Picks the private-browsing (or container) store of the tab the download came from. |
| `tabs.Tab.cookieStoreId` | **not supported** | 52 | no | Not used, for the reason above. |
| `menus` / `contextMenus` | **not supported** | 55 (`contextMenus` is an alias of `menus`) | 6 | "Download with Shunt" on links, images, video, audio and selections — desktop and Chromium only. |
| `tabs.create` / `update` / `remove` / `get` | 54 | 45 | 4–5 | Opens, reuses and closes the hand-over tab. Custom schemes such as `shunt:` are allowed; only privileged URLs are refused. |
| `tabs.query` | 85, partial ("may only return a subset of the matching tabs") | 45 | 16 | Popup asks only for the active tab of the current window. |
| `tabs.Tab.openerTabId` | **not supported** | 57 | 18 | Not used. |
| `action` + `default_popup` | 109 (mirror); shown as an add-on menu entry labelled with `default_title` | 109 | 88 | Settings and manual sending. |
| `action.setBadgeText` | mirror of 109 | 109 | 88 | Shows "off" when catching is disabled; purely cosmetic. |
| `permissions.contains` / `permissions.request` | 79 / **120** | 55 | 16 | Popup offers "Allow access" when the user has withheld or revoked the all-sites permission. |
| `storage.local`, `storage.onChanged` | 48 | 45 | 19 | Settings (never cookies or links). |
| `background.scripts` + `"type": "module"` | mirror of 48 / 112 | 48 / 112 | ignored in MV3 since 121 | Firefox runs `background.js` as a non-persistent event page. |
| `background.service_worker` | not supported, ignored since 121 | same | 88 | Chromium runs the same `background.js` as a module service worker. `web-ext lint` reports this one expected warning. |
| `host_permissions` | mirror of 109 | 109; shown in the install prompt since 127, user-revocable | 88 | `<all_urls>`, needed for webRequest on every site and for `cookies.getAll`. |
| `browser_specific_settings.gecko_android` | 113 | — | — | `strict_min_version` 142.0. |
| `browser_specific_settings.gecko.data_collection_permissions` | **142** | 140 | — | Required by addons.mozilla.org for new submissions since 2025-11-03. Hence the minimum versions 140 (desktop) and 142 (Android). |

## Resulting behaviour per browser

**Firefox for Android (target).** Automatic catching through blocking `webRequest`; no context menu and no
`downloads` fallback exist there, so the popup (add-on menu → Shunt Bridge) offers "Send this tab's address" and a
paste field for everything else. Magnet links clicked in a page never reach extensions; Firefox hands them to the
app registered for `magnet:` (Shunt registers it).

**Firefox desktop.** Blocking `webRequest`, plus `downloads.onCreated` for downloads that start without a
navigation response Bridge could judge, plus the context menu. Useful for development; the deep link only does
something on Android.

**Chromium-based Android browsers.** No blocking `webRequest` in MV3. If the browser exposes `downloads`, Bridge
cancels and erases each new download and hands it over; the browser may briefly show its own download UI first.
If it exposes `contextMenus`, the menu item appears. If it exposes neither, the popup says so and manual sending
is the only path. Chrome prints a warning for the `webRequestBlocking` permission and the Gecko-only manifest keys
and loads the extension anyway.

## Manifest V3 on Firefox for Android

Mozilla's [Firefox for Android developer page](https://extensionworkshop.com/documentation/develop/developing-extensions-for-firefox-for-android/)
recommends Manifest V2 for Android-targeted extensions because of three open MV3 issues (Bugzilla status checked on
2026-12-20):

| Issue | Bug | Status | How Bridge copes |
|---|---|---|---|
| No background service workers | [1573659](https://bugzilla.mozilla.org/show_bug.cgi?id=1573659) | NEW | `background.scripts` runs as an event page on Firefox; the service worker key is only for Chromium. |
| No visual cue for a pending `host_permissions` grant | [1820867](https://bugzilla.mozilla.org/show_bug.cgi?id=1820867) | NEW | The popup checks `permissions.contains({origins: ["<all_urls>"]})` and shows an "Allow access" banner that calls `permissions.request` from the click. |
| Host permission grants cannot be edited in the Add-ons Manager | [1812125](https://bugzilla.mozilla.org/show_bug.cgi?id=1812125) | REOPENED | Same banner: it is the only way back after the user declined or revoked access. |

Bridge stays on MV3 because the brief asks for it and because every capability it needs is available in MV3 on
Firefox for Android 142. Without the host permission, automatic catching and cookie reading stop, the popup says why,
and manual sending still works.

## Data declared to Firefox

`data_collection_permissions.required` lists `browsingActivity` (download and page URLs), `websiteActivity`
(the act of downloading) and `websiteContent` (cookies and request headers). Mozilla's definition covers any data
handled "outside the add-on or the local browser", and the Shunt app is outside the browser even though it is on the
same device. Nothing is sent to any server by Bridge.

## Known limitations

- Only unpartitioned cookies are sent. A server that needs partitioned cookies (a third-party frame under Total
  Cookie Protection or CHIPS) may refuse Shunt's request; switch Bridge off for that site and let the browser download.
- Only `GET` navigations are intercepted; form `POST` downloads stay with the browser because a URL cannot replay them.
- `blob:` and `data:` downloads (generated in the page) cannot be handed over; Bridge says so instead of failing silently.
- Downloads started by page scripts with `fetch()` + `<a download>` on a `blob:` are invisible to Bridge.
- The hand-over tab decides it is done from page focus and visibility events. If the browser reports neither when
  Shunt opens, the tab stays open with its buttons until the user closes it.

## Verification status

Logic is covered by `node --test` (payload encoding against golden vectors cross-checked with
`java.util.Base64.getUrlDecoder()`, the interception decision, size threshold, exclusions, settings, cookies, and
`background.js` driven through a fake `browser` namespace). `web-ext lint` reports 0 errors and the one
`service_worker` warning described above. Behaviour on a physical device (Firefox for Android's "Open in app"
prompt, focus/visibility events while Shunt's sheet is in front) has not been verified by automated tests.
