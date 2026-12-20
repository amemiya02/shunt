import { api, isGecko, menus, hasDownloadsApi } from './lib/platform.js';
import { loadSettings, normalizeSettings, STORAGE_KEY } from './lib/settings.js';
import { decideDownload, decideResponse, headerValue } from './lib/decide.js';
import { buildPayload, fitDeepLink, PayloadTooLargeError } from './lib/payload.js';
import { cookieHeaderFor, storeIdFor } from './lib/cookies.js';
import { defaultReferrer, hostOf, isExcluded } from './lib/hosts.js';
import { extractLinks, isHttpUrl, isMagnet, isSupportedUrl } from './lib/links.js';
import { t } from './lib/i18n.js';

/**
 * @typedef {import('./lib/settings.js').BridgeSettings} BridgeSettings
 *
 * @typedef {object} Handoff  one pending hand-over, held in memory only (it may contain cookies)
 * @property {string} [link]            shunt://add deep link
 * @property {string} [url]             the download itself
 * @property {string} [filename]
 * @property {boolean} [droppedCookies] cookies were removed to keep the link short enough
 * @property {'tooLong' | 'unsupported' | 'noLink'} [error]
 * @property {number} expires
 *
 * @typedef {object} HandoverRequest
 * @property {string} url
 * @property {string} [page]       page the link came from (Shunt reopens it to refresh an expired link)
 * @property {string} [referer]
 * @property {string} [userAgent]
 * @property {string} [filename]
 * @property {number} [tabId]      tab whose cookie store applies
 * @property {boolean} [incognito]
 * @property {string} [topUrl]     top-level page, for first-party isolation
 * @property {number} [reuseTabId] blank tab left behind by the cancelled navigation; becomes the helper tab
 */

const HANDOFF_PAGE = 'handoff/handoff.html';
const HANDOFF_TTL_MS = 2 * 60 * 1000;
const BYPASS_TTL_MS = 60 * 1000;
const MAX_TRACKED_REQUESTS = 256;
const MENU_ID = 'shunt-send';
const NAVIGATION_FILTER = { urls: ['<all_urls>'], types: ['main_frame', 'sub_frame'] };

/** @type {Promise<BridgeSettings> | null} */
let settingsPromise = null;

/** @returns {Promise<BridgeSettings>} */
function getSettings() {
  if (!settingsPromise) {
    settingsPromise = loadSettings(api.storage.local).catch((error) => {
      settingsPromise = null;
      console.error('Shunt Bridge: could not read settings:', error?.message ?? error);
      return normalizeSettings(undefined);
    });
  }
  return settingsPromise;
}

/** @type {Map<string, Handoff>} */
const handoffs = new Map();
/** @type {Map<number, number>} helper tab id → expiry; navigations there stay with the browser */
const bypassTabs = new Map();
/** @type {Map<string, number>} url → expiry */
const bypassUrls = new Map();
/** @type {Map<string, { referer: string, userAgent: string }>} requestId → headers the browser actually sent */
const sentHeaders = new Map();

function sweep() {
  const now = Date.now();
  for (const [key, entry] of handoffs) if (entry.expires < now) handoffs.delete(key);
  for (const [key, expiry] of bypassTabs) if (expiry < now) bypassTabs.delete(key);
  for (const [key, expiry] of bypassUrls) if (expiry < now) bypassUrls.delete(key);
}

/** @param {Omit<Handoff, 'expires'>} entry */
function putHandoff(entry) {
  sweep();
  const token = crypto.randomUUID();
  handoffs.set(token, { ...entry, expires: Date.now() + HANDOFF_TTL_MS });
  return token;
}

/**
 * @param {number | undefined} tabId
 * @param {...(string | undefined)} urls
 */
function isBypassed(tabId, ...urls) {
  sweep();
  if (typeof tabId === 'number' && bypassTabs.has(tabId)) return true;
  return urls.some((url) => !!url && bypassUrls.has(url));
}

/** @param {unknown} error */
function reportFailure(error) {
  console.error('Shunt Bridge: hand-over failed:', /** @type {Error} */ (error)?.message ?? error);
}

/**
 * @param {string} token
 * @param {number} [reuseTabId]
 */
async function openHandoffPage(token, reuseTabId) {
  const pageUrl = `${api.runtime.getURL(HANDOFF_PAGE)}#${token}`;
  if (typeof reuseTabId === 'number') {
    try {
      await api.tabs.update(reuseTabId, { url: pageUrl, active: true });
      return;
    } catch {
      // The tab went away in the meantime; open a fresh one.
    }
  }
  await api.tabs.create({ url: pageUrl, active: true });
}

/**
 * Builds the deep link and opens the helper tab that navigates to it.
 * @param {HandoverRequest} request
 * @param {BridgeSettings} settings
 */
async function handOver(request, settings) {
  const { url } = request;
  let cookie = '';
  if (settings.includeCookies && isHttpUrl(url)) {
    const storeId = await storeIdFor(api, request.tabId, request.incognito);
    cookie = await cookieHeaderFor(api, url, { storeId, topHost: hostOf(request.topUrl) || hostOf(request.page) });
  }
  /** @type {Omit<Handoff, 'expires'>} */
  let entry;
  try {
    const payload = buildPayload({
      url,
      cookie,
      referer: request.referer,
      userAgent: request.userAgent,
      page: request.page,
      filename: request.filename,
    });
    const { link, droppedCookies } = fitDeepLink(payload);
    entry = { link, url, filename: request.filename, droppedCookies };
  } catch (error) {
    entry = { url, filename: request.filename, error: error instanceof PayloadTooLargeError ? 'tooLong' : 'unsupported' };
  }
  await openHandoffPage(putHandoff(entry), request.reuseTabId);
}

/** @param {number} tabId */
async function getTab(tabId) {
  try {
    return await api.tabs.get(tabId);
  } catch {
    return undefined;
  }
}

/** @param {any} details webRequest.onSendHeaders details */
function onSendHeaders(details) {
  sentHeaders.delete(details.requestId);
  sentHeaders.set(details.requestId, {
    referer: headerValue(details.requestHeaders, 'referer') ?? '',
    userAgent: headerValue(details.requestHeaders, 'user-agent') ?? '',
  });
  if (sentHeaders.size > MAX_TRACKED_REQUESTS) {
    const oldest = sentHeaders.keys().next().value;
    if (oldest !== undefined) sentHeaders.delete(oldest);
  }
}

/**
 * Gecko only: a blocking listener may return a promise, and MV3 still allows blocking there.
 * @param {any} details webRequest.onHeadersReceived details
 */
async function onHeadersReceived(details) {
  const sent = sentHeaders.get(details.requestId);
  sentHeaders.delete(details.requestId);
  if (details.tabId < 0 || isBypassed(details.tabId, details.url)) return {};

  const settings = await getSettings();
  /** @type {string | undefined} */
  const pageUrl = details.type === 'main_frame' ? details.originUrl : (details.documentUrl ?? details.originUrl);
  const decision = decideResponse({
    url: details.url,
    method: details.method,
    type: details.type,
    statusCode: details.statusCode,
    responseHeaders: details.responseHeaders,
    pageUrl,
  }, settings);
  if (!decision.intercept) return {};

  const tab = await getTab(details.tabId);
  if (tab?.url && isExcluded([hostOf(tab.url)], settings.excludedSites)) return {};
  const page = isHttpUrl(pageUrl) ? pageUrl : undefined;

  handOver({
    url: details.url,
    page,
    referer: sent ? sent.referer : defaultReferrer(page, details.url),
    userAgent: sent?.userAgent || navigator.userAgent,
    filename: decision.filename,
    tabId: details.tabId,
    incognito: tab?.incognito,
    topUrl: tab?.url,
    reuseTabId: details.type === 'main_frame' && tab?.url === 'about:blank' ? tab.id : undefined,
  }, settings).catch(reportFailure);
  return { cancel: true };
}

/** @param {any} item downloads.DownloadItem */
async function onDownloadCreated(item) {
  if (item.byExtensionId && item.byExtensionId === api.runtime.id) return;
  if (isBypassed(undefined, item.url, item.finalUrl)) return;
  const settings = await getSettings();
  const decision = decideDownload(item, settings);
  if (!decision.intercept) return;
  try {
    await api.downloads.cancel(item.id);
  } catch {
    // Already finished or not cancellable: leave it with the browser rather than download twice.
    return;
  }
  try {
    await api.downloads.erase({ id: item.id });
  } catch {
    // Erasing only tidies the browser's download list.
  }
  const url = item.finalUrl || item.url;
  await handOver({
    url,
    page: isHttpUrl(item.referrer) ? item.referrer : undefined,
    referer: isHttpUrl(item.referrer) ? item.referrer : '',
    userAgent: navigator.userAgent,
    filename: decision.filename,
    incognito: item.incognito,
    topUrl: item.referrer,
  }, settings);
}

/**
 * @param {any} info menus.OnClickData
 * @param {any} tab
 */
async function onMenuClicked(info, tab) {
  if (info.menuItemId !== MENU_ID) return;
  const candidate = info.linkUrl || info.srcUrl || extractLinks(info.selectionText)[0] || '';
  if (!isSupportedUrl(candidate)) {
    await openHandoffPage(putHandoff({ error: candidate ? 'unsupported' : 'noLink' }));
    return;
  }
  const settings = await getSettings();
  const page = info.frameUrl || info.pageUrl || tab?.url;
  const magnet = isMagnet(candidate);
  await handOver({
    url: candidate,
    page: magnet || !isHttpUrl(page) ? undefined : page,
    referer: magnet ? '' : defaultReferrer(page, candidate),
    userAgent: magnet ? '' : navigator.userAgent,
    tabId: tab?.id,
    incognito: tab?.incognito,
    topUrl: tab?.url,
  }, settings);
}

async function setupMenus() {
  if (!menus) return;
  try {
    await menus.removeAll();
  } catch {
    // Nothing to remove on first install.
  }
  menus.create(
    { id: MENU_ID, title: t('menuSendToShunt'), contexts: ['link', 'image', 'video', 'audio', 'selection'] },
    () => void api.runtime.lastError,
  );
}

async function refreshActionState() {
  const settings = await getSettings();
  try {
    await api.action?.setBadgeText?.({ text: settings.enabled ? '' : t('badgeOff') });
  } catch {
    // Badges are cosmetic and absent on some mobile browsers.
  }
}

/**
 * @param {any} message
 * @param {any} sender
 */
async function handleMessage(message, sender) {
  switch (message?.type) {
    case 'popup:state':
      return { catchMode, contextMenu: !!menus };
    case 'popup:send': {
      const url = String(message.url ?? '').trim();
      if (!isSupportedUrl(url)) return { ok: false, error: 'unsupported' };
      const settings = await getSettings();
      const page = isHttpUrl(message.page) ? message.page : undefined;
      const magnet = isMagnet(url);
      await handOver({
        url,
        page: magnet ? undefined : page,
        referer: magnet ? '' : defaultReferrer(page, url),
        userAgent: magnet ? '' : navigator.userAgent,
        tabId: typeof message.tabId === 'number' ? message.tabId : undefined,
        incognito: message.incognito === true,
        topUrl: page,
      }, settings);
      return { ok: true };
    }
    case 'handoff:get': {
      sweep();
      const entry = handoffs.get(String(message.token));
      if (!entry) return null;
      const { expires: _expires, ...rest } = entry;
      return rest;
    }
    case 'handoff:bypass': {
      const entry = handoffs.get(String(message.token));
      if (!entry?.url || !isHttpUrl(entry.url)) return { ok: false };
      const until = Date.now() + BYPASS_TTL_MS;
      if (typeof sender.tab?.id === 'number') bypassTabs.set(sender.tab.id, until);
      bypassUrls.set(entry.url, until);
      return { ok: true, url: entry.url };
    }
    case 'handoff:done': {
      handoffs.delete(String(message.token));
      if (typeof sender.tab?.id === 'number') {
        try {
          await api.tabs.remove(sender.tab.id);
        } catch {
          // The user closed it already.
        }
      }
      return { ok: true };
    }
    default:
      return null;
  }
}

// Listeners are registered synchronously at top level so that event pages and service workers
// are woken for them after being suspended.

/** @type {'webRequest' | 'downloads' | 'none'} */
let catchMode = 'none';

if (isGecko && api.webRequest?.onHeadersReceived) {
  try {
    api.webRequest.onSendHeaders.addListener(onSendHeaders, NAVIGATION_FILTER, ['requestHeaders']);
    api.webRequest.onHeadersReceived.addListener(onHeadersReceived, NAVIGATION_FILTER, ['blocking', 'responseHeaders']);
    catchMode = 'webRequest';
  } catch (error) {
    console.warn('Shunt Bridge: blocking webRequest unavailable:', /** @type {Error} */ (error)?.message ?? error);
  }
}

if (hasDownloadsApi) {
  api.downloads.onCreated.addListener((/** @type {any} */ item) => {
    onDownloadCreated(item).catch(reportFailure);
  });
  if (catchMode === 'none') catchMode = 'downloads';
}

if (menus) {
  menus.onClicked.addListener((/** @type {any} */ info, /** @type {any} */ tab) => {
    onMenuClicked(info, tab).catch(reportFailure);
  });
}

api.runtime.onInstalled.addListener(() => {
  setupMenus().catch(reportFailure);
  refreshActionState().catch(reportFailure);
});

api.runtime.onStartup.addListener(() => {
  setupMenus().catch(reportFailure);
  refreshActionState().catch(reportFailure);
});

api.storage.onChanged.addListener((/** @type {any} */ changes, /** @type {string} */ area) => {
  if (area !== 'local' || !changes[STORAGE_KEY]) return;
  settingsPromise = Promise.resolve(normalizeSettings(changes[STORAGE_KEY].newValue));
  refreshActionState().catch(reportFailure);
});

api.runtime.onMessage.addListener((/** @type {any} */ message, /** @type {any} */ sender, /** @type {(r: unknown) => void} */ sendResponse) => {
  if (sender?.id !== api.runtime.id) return false;
  handleMessage(message, sender).then(sendResponse, (error) => {
    reportFailure(error);
    sendResponse({ ok: false, error: 'internal' });
  });
  return true;
});
