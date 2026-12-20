import { isSupportedUrl } from './links.js';

/**
 * Deep-link protocol understood by app.shunt.model.IntakeParser:
 *   shunt://add?d=<base64url(UTF-8 JSON), no padding>
 *   JSON: {"url": "...", "headers": {"Cookie": "...", "Referer": "...", "User-Agent": "..."}, "page": "...", "filename": "..."}
 * Absent values are omitted rather than sent as null: org.json's optString() would turn null into the text "null".
 */
export const DEEP_LINK_PREFIX = 'shunt://add?d=';

/**
 * Upper bound for the whole deep link. Android intents carry far more, but servers reject request
 * headers above 8–16 KB anyway and some intent pipelines log or copy the URI, so stay well below.
 */
export const MAX_DEEP_LINK_LENGTH = 32 * 1024;

/**
 * @typedef {object} HandoverPayload
 * @property {string} url
 * @property {Record<string, string>} [headers]
 * @property {string} [page]
 * @property {string} [filename]
 */

/**
 * @typedef {object} PayloadInput
 * @property {string} url
 * @property {string} [cookie]
 * @property {string} [referer]
 * @property {string} [userAgent]
 * @property {string} [page]
 * @property {string} [filename]
 */

export class PayloadTooLargeError extends Error {
  /** @param {number} length */
  constructor(length) {
    super(`Deep link would be ${length} characters, limit is ${MAX_DEEP_LINK_LENGTH}`);
    this.name = 'PayloadTooLargeError';
    this.length = length;
  }
}

/** @param {string | undefined} value */
function present(value) {
  return typeof value === 'string' && value.trim() !== '';
}

/**
 * @param {PayloadInput} input
 * @returns {HandoverPayload}
 */
export function buildPayload(input) {
  if (!isSupportedUrl(input.url)) throw new TypeError('Shunt accepts only http(s) and magnet links');
  /** @type {HandoverPayload} */
  const payload = { url: input.url };
  /** @type {Record<string, string>} */
  const headers = {};
  if (present(input.cookie)) headers.Cookie = /** @type {string} */ (input.cookie);
  if (present(input.referer)) headers.Referer = /** @type {string} */ (input.referer);
  if (present(input.userAgent)) headers['User-Agent'] = /** @type {string} */ (input.userAgent);
  if (Object.keys(headers).length) payload.headers = headers;
  if (present(input.page)) payload.page = /** @type {string} */ (input.page);
  if (present(input.filename)) payload.filename = /** @type {string} */ (input.filename);
  return payload;
}

/**
 * @param {Uint8Array} bytes
 * @returns {string} base64url without padding
 */
export function base64UrlEncode(bytes) {
  let binary = '';
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/**
 * Accepts base64url with or without padding, like android.util.Base64 with URL_SAFE.
 * @param {string} text
 * @returns {Uint8Array}
 */
export function base64UrlDecode(text) {
  const normalized = text.replace(/-/g, '+').replace(/_/g, '/');
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
  const binary = atob(padded);
  return Uint8Array.from(binary, (ch) => ch.charCodeAt(0));
}

/**
 * @param {HandoverPayload} payload
 * @returns {string}
 */
export function encodeDeepLink(payload) {
  return DEEP_LINK_PREFIX + base64UrlEncode(new TextEncoder().encode(JSON.stringify(payload)));
}

/**
 * Inverse of {@link encodeDeepLink}; used by tests and the hand-over page.
 * @param {string} link
 * @returns {HandoverPayload}
 */
export function decodeDeepLink(link) {
  const url = new URL(link);
  const packed = url.searchParams.get('d');
  if (url.protocol !== 'shunt:' || packed === null) throw new TypeError('Not a shunt://add deep link');
  return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(base64UrlDecode(packed)));
}

/**
 * Encodes [payload], dropping the Cookie header first when the link would be too long.
 * @param {HandoverPayload} payload
 * @param {number} [maxLength]
 * @returns {{ link: string, droppedCookies: boolean }}
 * @throws {PayloadTooLargeError} when even the cookie-less link is too long
 */
export function fitDeepLink(payload, maxLength = MAX_DEEP_LINK_LENGTH) {
  const link = encodeDeepLink(payload);
  if (link.length <= maxLength) return { link, droppedCookies: false };
  if (payload.headers?.Cookie !== undefined) {
    const { Cookie: _dropped, ...rest } = payload.headers;
    /** @type {HandoverPayload} */
    const slim = { ...payload };
    if (Object.keys(rest).length) slim.headers = rest;
    else delete slim.headers;
    const slimLink = encodeDeepLink(slim);
    if (slimLink.length <= maxLength) return { link: slimLink, droppedCookies: true };
    throw new PayloadTooLargeError(slimLink.length);
  }
  throw new PayloadTooLargeError(link.length);
}
