import { hostOf, isExcluded } from './hosts.js';
import { isHttpUrl } from './links.js';

/**
 * @typedef {import('./settings.js').BridgeSettings} BridgeSettings
 * @typedef {{ name: string, value?: string }} HttpHeader
 * @typedef {HttpHeader[] | Record<string, string>} HeaderList
 *
 * @typedef {object} Decision
 * @property {boolean} intercept
 * @property {string} reason   why: 'attachment' | 'mime' | 'extension' | 'download' when intercepting,
 *                             otherwise the rule that let the browser keep it
 * @property {string} filename best file name known so far ('' when none)
 * @property {number} size     bytes, -1 when unknown
 * @property {string} mime     lower-case MIME essence, '' when unknown
 */

/**
 * @param {HeaderList | null | undefined} headers
 * @param {string} name
 * @returns {string | undefined}
 */
export function headerValue(headers, name) {
  if (!headers) return undefined;
  const wanted = name.toLowerCase();
  if (Array.isArray(headers)) {
    for (const header of headers) {
      if (header && typeof header.name === 'string' && header.name.toLowerCase() === wanted) return header.value ?? '';
    }
    return undefined;
  }
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === wanted) return value;
  }
  return undefined;
}

/**
 * Lower-case MIME essence of Content-Type ("Text/HTML; charset=utf-8" → "text/html").
 * @param {HeaderList | null | undefined} headers
 */
export function mimeOf(headers) {
  const value = headerValue(headers, 'content-type');
  return value ? value.split(';')[0].trim().toLowerCase() : '';
}

/**
 * Total size of the resource: Content-Range's total for 206, Content-Length otherwise. -1 when unknown.
 * @param {HeaderList | null | undefined} headers
 * @param {number} [statusCode]
 */
export function contentLength(headers, statusCode = 200) {
  if (statusCode === 206) {
    const range = headerValue(headers, 'content-range');
    const total = range?.match(/\/\s*(\d+)\s*$/);
    if (total) return Number(total[1]);
    return -1;
  }
  const length = headerValue(headers, 'content-length');
  if (length && /^\s*\d+\s*$/.test(length)) return Number(length);
  return -1;
}

/**
 * Re-decodes header text that is really UTF-8 but was handed to us byte-per-char (Latin-1).
 * @param {string} value
 */
function repairUtf8(value) {
  if (!/[\u0080-\u00ff]/.test(value) || /[^\u0000-\u00ff]/.test(value)) return value;
  const bytes = Uint8Array.from(value, (ch) => ch.charCodeAt(0));
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    return value;
  }
}

/**
 * Decodes an RFC 8187 ext-value: charset'language'percent-encoded.
 * @param {string} value
 * @returns {string | null}
 */
function decodeExtValue(value) {
  const match = value.match(/^([\w!#$%&+^`{}~-]*)'[\w-]*'(.*)$/);
  if (!match) return null;
  const charset = match[1].toLowerCase();
  const encoded = match[2];
  try {
    if (charset === 'utf-8' || charset === '') return decodeURIComponent(encoded);
    if (charset === 'iso-8859-1' || charset === 'latin1') {
      return encoded.replace(/%([0-9a-f]{2})/gi, (_, hex) => String.fromCharCode(parseInt(hex, 16)));
    }
  } catch {
    return null;
  }
  return null;
}

/** @param {string} value */
function unquote(value) {
  const trimmed = value.trim();
  if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
    return trimmed.slice(1, -1).replace(/\\(.)/g, '$1');
  }
  return trimmed;
}

/**
 * Strips directories and characters no file system accepts; mirrors Links.sanitizeFileName's spirit
 * without its "download" fallback, so callers can tell "no name" apart.
 * @param {string} name
 */
export function cleanFileName(name) {
  const base = name.split(/[\\/]/).pop() ?? '';
  return base.replace(/[\u0000-\u001f\u007f]/g, '').trim().replace(/^\.+|\.+$/g, '').slice(0, 200);
}

/**
 * RFC 6266 Content-Disposition. `filename*` wins over `filename`. The disposition type follows Gecko:
 * empty, "inline" or a header that starts with "filename" is inline, anything else is an attachment.
 * @param {string | null | undefined} header
 * @returns {{ attachment: boolean, filename: string }}
 */
export function parseContentDisposition(header) {
  if (!header || !header.trim()) return { attachment: false, filename: '' };
  const value = header.trim();
  const type = value.split(';')[0].trim().toLowerCase();
  const attachment = !(type === '' || type === 'inline' || type.startsWith('filename'));

  /** @type {Record<string, string>} */
  const params = {};
  const paramPattern = /(?:^|;)\s*([^=;\s]+)\s*=\s*("(?:[^"\\]|\\.)*"|[^;]*)/g;
  for (const match of value.matchAll(paramPattern)) {
    const key = match[1].toLowerCase();
    if (!(key in params)) params[key] = match[2];
  }

  let filename = '';
  if (params['filename*'] !== undefined) {
    filename = decodeExtValue(unquote(params['filename*'])) ?? '';
  }
  if (!filename && params.filename !== undefined) {
    let plain = unquote(params.filename);
    if (/%[0-9a-f]{2}/i.test(plain)) {
      try {
        plain = decodeURIComponent(plain);
      } catch {
        // Not percent-encoded after all; keep the literal text.
      }
    }
    filename = repairUtf8(plain);
  }
  return { attachment, filename: cleanFileName(filename) };
}

/**
 * Last path segment of a URL, percent-decoded. '' for directory-like URLs.
 * @param {string} url
 */
export function filenameFromUrl(url) {
  let pathname;
  try {
    pathname = new URL(url).pathname;
  } catch {
    return '';
  }
  const segment = pathname.split('/').pop() ?? '';
  if (!segment) return '';
  try {
    return cleanFileName(decodeURIComponent(segment));
  } catch {
    return cleanFileName(segment);
  }
}

/**
 * Same rule as Links.extensionOf: text after the last dot, 1–8 characters, lower case.
 * @param {string} fileName
 */
export function extensionOf(fileName) {
  const dot = fileName.lastIndexOf('.');
  if (dot < 0) return '';
  const ext = fileName.slice(dot + 1).toLowerCase();
  return ext.length >= 1 && ext.length <= 8 ? ext : '';
}

const RENDERABLE_EXACT = new Set([
  'application/xhtml+xml',
  'application/xml',
  'application/json',
  'application/ld+json',
  'application/manifest+json',
  'application/javascript',
  'application/x-javascript',
  'application/ecmascript',
  'application/pdf',
  'application/rss+xml',
  'application/atom+xml',
  'application/ogg',
  'multipart/x-mixed-replace',
]);

/**
 * Whether a browser shows this type itself (page, image, player, PDF viewer) rather than saving it.
 * @param {string} mime lower-case essence
 */
export function isRenderableMime(mime) {
  if (!mime) return false;
  if (RENDERABLE_EXACT.has(mime)) return true;
  const [top] = mime.split('/');
  return top === 'text' || top === 'image' || top === 'video' || top === 'audio';
}

/** @param {string} mime */
function isHtml(mime) {
  return mime === 'text/html' || mime === 'application/xhtml+xml';
}

/**
 * @param {number} status
 */
function isSuccess(status) {
  return status >= 200 && status < 300 && status !== 204 && status !== 205;
}

/**
 * Decides whether a navigation response (webRequest.onHeadersReceived) should go to Shunt.
 *
 * @param {object} input
 * @param {string} input.url            final URL of the response
 * @param {string} [input.method]
 * @param {string} [input.type]         webRequest ResourceType
 * @param {number} input.statusCode
 * @param {HeaderList} [input.responseHeaders]
 * @param {string} [input.pageUrl]      page the request came from, for site exclusion
 * @param {BridgeSettings} settings
 * @returns {Decision}
 */
export function decideResponse(input, settings) {
  const mime = mimeOf(input.responseHeaders);
  const size = contentLength(input.responseHeaders, input.statusCode);
  const disposition = parseContentDisposition(headerValue(input.responseHeaders, 'content-disposition'));
  const filename = disposition.filename || filenameFromUrl(input.url);
  /** @param {boolean} intercept @param {string} reason @returns {Decision} */
  const result = (intercept, reason) => ({ intercept, reason, filename, size, mime });

  if (!settings.enabled) return result(false, 'disabled');
  if ((input.method ?? 'GET').toUpperCase() !== 'GET') return result(false, 'method');
  if (input.type && input.type !== 'main_frame' && input.type !== 'sub_frame') return result(false, 'type');
  if (!isSuccess(input.statusCode)) return result(false, 'status');
  if (!isHttpUrl(input.url)) return result(false, 'scheme');
  if (isExcluded([hostOf(input.url), hostOf(input.pageUrl)], settings.excludedSites)) return result(false, 'excluded');

  let trigger = '';
  if (disposition.attachment) {
    trigger = 'attachment';
  } else if (mime && !isRenderableMime(mime)) {
    trigger = 'mime';
  } else if (!isHtml(mime) && settings.extensions.includes(extensionOf(filename))) {
    trigger = 'extension';
  }
  if (!trigger) return result(false, isHtml(mime) ? 'html' : 'renderable');
  if (size >= 0 && size < settings.thresholdBytes) return result(false, 'small');
  return result(true, trigger);
}

/**
 * Decides whether a download the browser already started (downloads.onCreated) should move to Shunt.
 * The browser has already judged it a download, so only scheme, exclusions and size matter.
 *
 * @param {object} item  the subset of downloads.DownloadItem we read
 * @param {string} item.url
 * @param {string} [item.finalUrl]
 * @param {string} [item.referrer]
 * @param {string} [item.filename]
 * @param {string} [item.mime]
 * @param {number} [item.totalBytes]
 * @param {number} [item.fileSize]
 * @param {BridgeSettings} settings
 * @returns {Decision}
 */
export function decideDownload(item, settings) {
  const url = item.finalUrl || item.url;
  const filename = cleanFileName(item.filename ?? '') || filenameFromUrl(url);
  const known = [item.totalBytes, item.fileSize].find((n) => typeof n === 'number' && n > 0);
  const size = known ?? -1;
  const mime = (item.mime ?? '').split(';')[0].trim().toLowerCase();
  /** @param {boolean} intercept @param {string} reason @returns {Decision} */
  const result = (intercept, reason) => ({ intercept, reason, filename, size, mime });

  if (!settings.enabled) return result(false, 'disabled');
  if (!isHttpUrl(url)) return result(false, 'scheme');
  if (isExcluded([hostOf(url), hostOf(item.url), hostOf(item.referrer)], settings.excludedSites)) {
    return result(false, 'excluded');
  }
  if (size >= 0 && size < settings.thresholdBytes) return result(false, 'small');
  return result(true, 'download');
}
