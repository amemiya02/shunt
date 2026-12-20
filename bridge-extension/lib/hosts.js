/**
 * Lower-case host name of a URL without a trailing dot, or '' when the URL has no host.
 * @param {string | null | undefined} url
 * @returns {string}
 */
export function hostOf(url) {
  if (!url) return '';
  try {
    return new URL(url).hostname.toLowerCase().replace(/\.$/, '');
  } catch {
    return '';
  }
}

/**
 * Turns what a user types into an exclusion entry ("example.com", "*.example.com",
 * "https://www.example.com/path", "例子.测试") into a bare, punycoded host. '' when invalid.
 * @param {string | null | undefined} input
 * @returns {string}
 */
export function normalizeSite(input) {
  if (typeof input !== 'string') return '';
  let value = input.trim().toLowerCase();
  if (!value) return '';
  value = value.replace(/^\*\./, '').replace(/^\./, '');
  const candidate = /^[a-z][a-z0-9+.-]*:\/\//.test(value) ? value : `http://${value}`;
  let host;
  try {
    host = new URL(candidate).hostname;
  } catch {
    return '';
  }
  host = host.replace(/\.$/, '');
  if (!host || host.includes('*')) return '';
  return host;
}

/**
 * The entry the popup adds for "don't catch downloads on this site": the host without a leading "www.".
 * Entries match sub-domains, so this also covers the bare host.
 * @param {string} host
 */
export function siteForHost(host) {
  const normalized = normalizeSite(host);
  return normalized.startsWith('www.') && normalized.split('.').length > 2 ? normalized.slice(4) : normalized;
}

/**
 * True when [host] is [site] or one of its sub-domains.
 * @param {string} host
 * @param {string} site
 */
export function matchesSite(host, site) {
  if (!host || !site) return false;
  return host === site || host.endsWith(`.${site}`);
}

/**
 * @param {Array<string | null | undefined>} hosts hosts involved in a transfer (file host, page host…)
 * @param {readonly string[]} excludedSites normalized entries
 */
export function isExcluded(hosts, excludedSites) {
  if (!excludedSites.length) return false;
  return hosts.some((host) => !!host && excludedSites.some((site) => matchesSite(host, site)));
}

/**
 * The Referer a browser sends under the default `strict-origin-when-cross-origin` policy.
 * Used only when the real request header is not observable (context menu, popup, Chromium).
 * @param {string | null | undefined} pageUrl
 * @param {string} targetUrl
 * @returns {string}
 */
export function defaultReferrer(pageUrl, targetUrl) {
  if (!pageUrl) return '';
  let page;
  let target;
  try {
    page = new URL(pageUrl);
    target = new URL(targetUrl);
  } catch {
    return '';
  }
  if (page.protocol !== 'http:' && page.protocol !== 'https:') return '';
  if (page.protocol === 'https:' && target.protocol === 'http:') return '';
  if (page.origin === target.origin) {
    page.hash = '';
    page.username = '';
    page.password = '';
    return page.href;
  }
  return `${page.origin}/`;
}
