/**
 * The WebExtension namespace: `browser` in Firefox (promise-based), `chrome` in Chromium (MV3 methods return promises too).
 * @type {any}
 */
export const api = /** @type {any} */ (globalThis).browser ?? /** @type {any} */ (globalThis).chrome;

/** Gecko-only API; Chromium has no equivalent. */
export const isGecko = typeof api?.runtime?.getBrowserInfo === 'function';

/** The context-menu namespace where it exists (desktop Firefox, Chromium); Firefox for Android has none. */
export const menus = api?.menus ?? api?.contextMenus ?? null;

export const hasDownloadsApi = typeof api?.downloads?.onCreated?.addListener === 'function';

export const ALL_URLS = { origins: ['<all_urls>'] };

/** @returns {Promise<boolean>} whether the user (still) grants access to all sites */
export async function hasHostAccess() {
  if (typeof api?.permissions?.contains !== 'function') return true;
  try {
    return await api.permissions.contains(ALL_URLS);
  } catch {
    return false;
  }
}
