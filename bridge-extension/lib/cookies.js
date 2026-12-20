import { matchesSite } from './hosts.js';

/**
 * @typedef {{ name: string, value: string, firstPartyDomain?: string }} CookieLike
 */

/**
 * Cookie request-header value, in the order the cookies API returns them (longest path first,
 * as RFC 6265 §5.4 asks and as the browser itself would send them).
 * @param {readonly CookieLike[]} cookies
 */
export function joinCookies(cookies) {
  return cookies
    .filter((c) => typeof c.name === 'string' && typeof c.value === 'string')
    .map((c) => (c.name === '' ? c.value : `${c.name}=${c.value}`))
    .join('; ');
}

/**
 * With first-party isolation on, a cookie belongs to the top-level site it was set under.
 * @param {string | undefined} firstPartyDomain
 * @param {string} topHost
 */
export function firstPartyMatches(firstPartyDomain, topHost) {
  if (!firstPartyDomain) return true;
  return matchesSite(topHost, firstPartyDomain);
}

/**
 * Cookie store of a tab (private browsing and containers have their own), or undefined for the default.
 * @param {any} api WebExtension namespace
 * @param {number | undefined} tabId
 * @param {boolean} [incognito]
 * @returns {Promise<string | undefined>}
 */
export async function storeIdFor(api, tabId, incognito) {
  if (typeof api.cookies?.getAllCookieStores !== 'function') return undefined;
  try {
    const stores = await api.cookies.getAllCookieStores();
    if (typeof tabId === 'number' && tabId >= 0) {
      const byTab = stores.find((/** @type {any} */ s) => Array.isArray(s.tabIds) && s.tabIds.includes(tabId));
      if (byTab) return byTab.id;
    }
    if (incognito) {
      const privateStore = stores.find((/** @type {any} */ s) => s.incognito === true);
      if (privateStore) return privateStore.id;
    }
  } catch {
    // Store lookup is best effort; the default store is right for ordinary tabs.
  }
  return undefined;
}

/**
 * The Cookie header the browser holds for [url] in the given store (unpartitioned cookies; see COMPAT.md).
 * Returns '' when the cookies API is missing or access is not granted for the host.
 * @param {any} api WebExtension namespace
 * @param {string} url
 * @param {{ storeId?: string, topHost?: string }} [context]
 * @returns {Promise<string>}
 */
export async function cookieHeaderFor(api, url, context = {}) {
  if (typeof api.cookies?.getAll !== 'function') return '';
  /** @type {Record<string, unknown>} */
  const query = { url };
  if (context.storeId) query.storeId = context.storeId;
  try {
    return joinCookies(await api.cookies.getAll(query));
  } catch (error) {
    // Firefox throws when first-party isolation is enabled and firstPartyDomain is not given.
    if (!String(/** @type {Error} */ (error)?.message ?? error).includes('firstPartyDomain')) return '';
  }
  try {
    const all = await api.cookies.getAll({ ...query, firstPartyDomain: null });
    const topHost = context.topHost || new URL(url).hostname;
    return joinCookies(all.filter((/** @type {CookieLike} */ c) => firstPartyMatches(c.firstPartyDomain, topHost)));
  } catch {
    return '';
  }
}
