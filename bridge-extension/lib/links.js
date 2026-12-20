// Mirrors app.shunt.model.Links so the extension and the app agree on what a link is.

const LINK_PATTERN = /\b(?:https?:\/\/[^\s<>"'`]+|magnet:\?[^\s<>"'`]+)/gi;
const TRAILING = new Set(['.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '，', '。', '；', '）', '】']);

/**
 * All http(s) and magnet links in free text, in order, de-duplicated.
 * @param {string | null | undefined} text
 * @returns {string[]}
 */
export function extractLinks(text) {
  if (!text || !text.trim()) return [];
  const seen = new Set();
  /** @type {string[]} */
  const out = [];
  for (const match of text.matchAll(LINK_PATTERN)) {
    let value = match[0];
    let end = value.length;
    while (end > 0 && TRAILING.has(value[end - 1])) end--;
    value = value.slice(0, end);
    if (value.length > 10 && !seen.has(value)) {
      seen.add(value);
      out.push(value);
    }
  }
  return out;
}

/**
 * Same rule as IntakeParser.isSupported: Shunt only accepts http(s) and magnet links.
 * @param {string | null | undefined} url
 */
export function isSupportedUrl(url) {
  return typeof url === 'string' && /^(?:https?:\/\/|magnet:)/i.test(url);
}

/** @param {string | null | undefined} url */
export function isHttpUrl(url) {
  return typeof url === 'string' && /^https?:\/\//i.test(url);
}

/** @param {string | null | undefined} url */
export function isMagnet(url) {
  return typeof url === 'string' && /^magnet:/i.test(url);
}
