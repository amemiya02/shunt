// Loads background.js against a fake Firefox `browser` namespace and drives its listeners.

import { test } from 'node:test';
import assert from 'node:assert/strict';

const EXTENSION_ID = 'shunt-bridge@app.shunt';
const BASE = 'moz-extension://0000/';
const MB = 1024 * 1024;
const OTHER_ZIP = 'https://dl.example.com/files/other.zip';

function event() {
  /** @type {{ fn: Function, args: unknown[] }[]} */
  const listeners = [];
  return {
    listeners,
    addListener(/** @type {Function} */ fn, /** @type {unknown[]} */ ...args) {
      listeners.push({ fn, args });
    },
  };
}

/** @type {Record<string, unknown>} */
const stored = {};
const calls = {
  created: /** @type {any[]} */ ([]),
  updated: /** @type {any[]} */ ([]),
  removed: /** @type {number[]} */ ([]),
  cancelled: /** @type {number[]} */ ([]),
  erased: /** @type {any[]} */ ([]),
  cookieQueries: /** @type {any[]} */ ([]),
  menus: /** @type {any[]} */ ([]),
};
/** @type {Record<number, any>} */
const tabs = {
  5: { id: 5, url: 'https://www.example.com/page', incognito: false },
  6: { id: 6, url: 'about:blank', incognito: false },
  8: { id: 8, url: 'https://private.example.com/', incognito: true },
};

const fake = {
  runtime: {
    id: EXTENSION_ID,
    lastError: undefined,
    getBrowserInfo: async () => ({ name: 'Firefox', version: '150.0' }),
    getURL: (/** @type {string} */ path) => BASE + path,
    onInstalled: event(),
    onStartup: event(),
    onMessage: event(),
  },
  storage: {
    local: {
      async get(/** @type {string} */ key) {
        return key in stored ? { [key]: structuredClone(stored[key]) } : {};
      },
      async set(/** @type {Record<string, unknown>} */ items) {
        Object.assign(stored, structuredClone(items));
      },
    },
    onChanged: event(),
  },
  webRequest: { onSendHeaders: event(), onHeadersReceived: event() },
  downloads: {
    onCreated: event(),
    async cancel(/** @type {number} */ id) {
      calls.cancelled.push(id);
    },
    async erase(/** @type {unknown} */ query) {
      calls.erased.push(query);
      return [];
    },
  },
  tabs: {
    async get(/** @type {number} */ id) {
      if (!tabs[id]) throw new Error('no tab');
      return tabs[id];
    },
    async create(/** @type {any} */ props) {
      calls.created.push(props);
      return { id: 100 + calls.created.length };
    },
    async update(/** @type {number} */ id, /** @type {any} */ props) {
      calls.updated.push({ id, ...props });
      return { id };
    },
    async remove(/** @type {number} */ id) {
      calls.removed.push(id);
    },
  },
  cookies: {
    async getAll(/** @type {any} */ query) {
      calls.cookieQueries.push(query);
      return query.storeId === 'firefox-private' ? [{ name: 'p', value: '1' }] : [{ name: 'sid', value: 'abc' }, { name: 'lang', value: 'zh' }];
    },
    async getAllCookieStores() {
      return [
        { id: 'firefox-default', tabIds: [5, 6] },
        { id: 'firefox-private', tabIds: [8], incognito: true },
      ];
    },
  },
  contextMenus: {
    onClicked: event(),
    async removeAll() {},
    create(/** @type {any} */ props, /** @type {Function} */ callback) {
      calls.menus.push(props);
      callback?.();
    },
  },
  i18n: { getMessage: (/** @type {string} */ key) => key, getUILanguage: () => 'en' },
  action: { async setBadgeText() {} },
};

/** @type {any} */ (globalThis).browser = fake;
await import('../background.js');

/** @param {() => boolean} condition */
async function until(condition) {
  for (let i = 0; i < 200 && !condition(); i++) await new Promise((r) => setTimeout(r, 1));
  assert.ok(condition(), 'condition not reached');
}

/**
 * @param {any} message
 * @param {any} [sender]
 */
function sendMessage(message, sender = { id: EXTENSION_ID, url: `${BASE}popup/popup.html` }) {
  return new Promise((resolve) => {
    const keepOpen = fake.runtime.onMessage.listeners[0].fn(message, sender, resolve);
    if (keepOpen !== true) resolve(undefined);
  });
}

/** @param {string} pageUrl */
function tokenOf(pageUrl) {
  assert.ok(pageUrl.startsWith(`${BASE}handoff/handoff.html#`), pageUrl);
  return pageUrl.slice(pageUrl.indexOf('#') + 1);
}

/** @param {string} link */
function decode(link) {
  return JSON.parse(Buffer.from(/** @type {string} */ (new URL(link).searchParams.get('d')), 'base64url').toString('utf8'));
}

const onHeadersReceived = () => fake.webRequest.onHeadersReceived.listeners[0];
const onSendHeaders = () => fake.webRequest.onSendHeaders.listeners[0];

/** @param {Partial<any>} overrides */
function zipResponse(overrides = {}) {
  return {
    requestId: 'r1',
    tabId: 5,
    url: 'https://dl.example.com/files/app.zip',
    method: 'GET',
    type: 'main_frame',
    statusCode: 200,
    originUrl: 'https://www.example.com/page',
    responseHeaders: [
      { name: 'Content-Type', value: 'application/zip' },
      { name: 'Content-Length', value: String(20 * MB) },
      { name: 'Content-Disposition', value: 'attachment; filename="app-1.0.zip"' },
    ],
    ...overrides,
  };
}

test('registers blocking navigation listeners on Gecko', () => {
  const listener = onHeadersReceived();
  assert.deepEqual(listener.args[0], { urls: ['<all_urls>'], types: ['main_frame', 'sub_frame'] });
  assert.deepEqual(listener.args[1], ['blocking', 'responseHeaders']);
  assert.deepEqual(onSendHeaders().args[1], ['requestHeaders']);
  assert.equal(fake.downloads.onCreated.listeners.length, 1);
});

test('creates the context menu on install', async () => {
  for (const { fn } of fake.runtime.onInstalled.listeners) fn({ reason: 'install' });
  await until(() => calls.menus.length === 1);
  assert.deepEqual(calls.menus[0].contexts, ['link', 'image', 'video', 'audio', 'selection']);
});

test('popup state reports the interception mode', async () => {
  assert.deepEqual(await sendMessage({ type: 'popup:state' }), { catchMode: 'webRequest', contextMenu: true });
});

test('cancels an attachment and hands it over with cookies and the headers the browser sent', async () => {
  onSendHeaders().fn({
    requestId: 'r1',
    requestHeaders: [
      { name: 'Referer', value: 'https://www.example.com/' },
      { name: 'User-Agent', value: 'Mozilla/5.0 (Android 15; Mobile; rv:150.0) Gecko/150.0 Firefox/150.0' },
      { name: 'Cookie', value: 'must-not-be-copied=1' },
    ],
  });
  const result = await onHeadersReceived().fn(zipResponse());
  assert.deepEqual(result, { cancel: true });
  await until(() => calls.created.length === 1);
  assert.equal(calls.created[0].active, true);

  const entry = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[0].url) }, { id: EXTENSION_ID, tab: { id: 101 } }));
  assert.equal(entry.droppedCookies, false);
  assert.equal(entry.filename, 'app-1.0.zip');
  assert.deepEqual(decode(entry.link), {
    url: 'https://dl.example.com/files/app.zip',
    headers: {
      Cookie: 'sid=abc; lang=zh',
      Referer: 'https://www.example.com/',
      'User-Agent': 'Mozilla/5.0 (Android 15; Mobile; rv:150.0) Gecko/150.0 Firefox/150.0',
    },
    page: 'https://www.example.com/page',
    filename: 'app-1.0.zip',
  });
  assert.deepEqual(calls.cookieQueries.at(-1), { url: 'https://dl.example.com/files/app.zip', storeId: 'firefox-default' });
});

test('lets small files, pages and unrelated requests through', async () => {
  const small = zipResponse({ responseHeaders: [{ name: 'Content-Type', value: 'application/zip' }, { name: 'Content-Length', value: '1000' }] });
  assert.deepEqual(await onHeadersReceived().fn(small), {});
  const page = zipResponse({ url: 'https://www.example.com/', responseHeaders: [{ name: 'Content-Type', value: 'text/html' }] });
  assert.deepEqual(await onHeadersReceived().fn(page), {});
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ tabId: -1 })), {});
  assert.equal(calls.created.length, 1);
});

test('reuses the blank tab a download link opened and uses the private cookie store', async () => {
  const before = calls.updated.length;
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ requestId: 'r2', tabId: 6 })), { cancel: true });
  await until(() => calls.updated.length === before + 1);
  assert.equal(calls.updated.at(-1).id, 6);
  tokenOf(calls.updated.at(-1).url);

  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ requestId: 'r3', tabId: 8, originUrl: 'https://private.example.com/' })), { cancel: true });
  await until(() => calls.created.length === 2);
  const entry = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[1].url) }));
  assert.equal(decode(entry.link).headers.Cookie, 'p=1');
  assert.equal(decode(entry.link).headers.Referer, 'https://private.example.com/', 'strict-origin-when-cross-origin fallback');
});

test('"download in the browser" bypasses the helper tab and the URL, then done closes the tab', async () => {
  const token = tokenOf(calls.created[0].url);
  const helper = { id: EXTENSION_ID, tab: { id: 101 } };
  assert.deepEqual(await sendMessage({ type: 'handoff:bypass', token }, helper), { ok: true, url: 'https://dl.example.com/files/app.zip' });
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ tabId: 101, url: 'https://mirror.example.net/app.zip' })), {}, 'tab bypass covers redirects');
  assert.deepEqual(await sendMessage({ type: 'handoff:done', token }, helper), { ok: true });
  assert.deepEqual(calls.removed, [101]);
  assert.equal(await sendMessage({ type: 'handoff:get', token }), null);
});

test('honours the master switch and site exclusions from storage changes', async () => {
  const change = (/** @type {any} */ value) => {
    for (const { fn } of fake.storage.onChanged.listeners) fn({ settings: { newValue: value } }, 'local');
  };
  change({ enabled: false });
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ requestId: 'r4', url: OTHER_ZIP })), {});
  change({ enabled: true, excludedSites: ['example.com'] });
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ requestId: 'r5', url: OTHER_ZIP })), {});
  change({ enabled: true, includeCookies: false });
  assert.deepEqual(await onHeadersReceived().fn(zipResponse({ requestId: 'r6', url: OTHER_ZIP })), { cancel: true });
  await until(() => calls.created.length === 3);
  const entry = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[2].url) }));
  assert.equal(decode(entry.link).headers.Cookie, undefined);
  change({});
});

test('downloads.onCreated fallback cancels, erases and hands over', async () => {
  fake.downloads.onCreated.listeners[0].fn({
    id: 42,
    url: 'https://a.example/get?id=7',
    finalUrl: 'https://cdn.a.example/big.iso',
    referrer: 'https://a.example/list',
    filename: '',
    mime: 'application/x-iso9660-image',
    totalBytes: 700 * MB,
    incognito: false,
  });
  await until(() => calls.created.length === 4);
  assert.deepEqual(calls.cancelled, [42]);
  assert.deepEqual(calls.erased, [{ id: 42 }]);
  const entry = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[3].url) }));
  const payload = decode(entry.link);
  assert.equal(payload.url, 'https://cdn.a.example/big.iso');
  assert.equal(payload.filename, 'big.iso');
  assert.equal(payload.headers.Referer, 'https://a.example/list');
});

test('context menu hands over the first link of a selection and reports blob: media', async () => {
  const click = fake.contextMenus.onClicked.listeners[0].fn;
  click({ menuItemId: 'shunt-send', selectionText: 'mirror: magnet:?xt=urn:btih:abcdef0123 or https://x.example/y.zip', pageUrl: 'https://forum.example/t/1' }, tabs[5]);
  await until(() => calls.created.length === 5);
  const entry = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[4].url) }));
  assert.deepEqual(decode(entry.link), { url: 'magnet:?xt=urn:btih:abcdef0123' }, 'magnets carry no headers');

  click({ menuItemId: 'shunt-send', srcUrl: 'blob:https://video.example/123', pageUrl: 'https://video.example/watch' }, tabs[5]);
  await until(() => calls.created.length === 6);
  const failed = /** @type {any} */ (await sendMessage({ type: 'handoff:get', token: tokenOf(calls.created[5].url) }));
  assert.equal(failed.error, 'unsupported');
  assert.equal(failed.link, undefined);
});

test('popup send validates the link', async () => {
  assert.deepEqual(await sendMessage({ type: 'popup:send', url: 'javascript:alert(1)' }), { ok: false, error: 'unsupported' });
  assert.deepEqual(await sendMessage({ type: 'popup:send', url: 'https://a.example/f.bin', page: 'https://a.example/', tabId: 5 }), { ok: true });
  await until(() => calls.created.length === 7);
});

test('ignores messages from other extensions', async () => {
  const keepOpen = fake.runtime.onMessage.listeners[0].fn({ type: 'popup:state' }, { id: 'evil@example' }, () => {});
  assert.equal(keepOpen, false);
});
