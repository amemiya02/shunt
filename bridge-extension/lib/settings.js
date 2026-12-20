import { normalizeSite } from './hosts.js';

/**
 * @typedef {object} BridgeSettings
 * @property {boolean} enabled          catch downloads automatically
 * @property {number} thresholdBytes    hand over only responses at least this big when the size is known; 0 = any size
 * @property {string[]} extensions      file extensions caught even when the browser could display them (lower case, no dot)
 * @property {string[]} excludedSites   hosts (and their sub-domains) where nothing is caught
 * @property {boolean} includeCookies   pass the site's cookies to Shunt
 */

export const STORAGE_KEY = 'settings';

export const MAX_THRESHOLD_BYTES = 1024 ** 4;

/** @type {Readonly<BridgeSettings>} */
export const DEFAULT_SETTINGS = Object.freeze({
  enabled: true,
  thresholdBytes: 1024 * 1024,
  extensions: Object.freeze([
    'zip', 'rar', '7z', 'tar', 'gz', 'tgz', 'bz2', 'xz', 'zst', 'iso', 'img', 'dmg',
    'apk', 'apks', 'xapk', 'apkm', 'exe', 'msi', 'deb', 'rpm', 'appimage', 'bin',
    'mp4', 'mkv', 'webm', 'mov', 'avi', 'flv', 'm4v', 'wmv', '3gp',
    'mp3', 'flac', 'm4a', 'aac', 'ogg', 'opus', 'wav', 'wma',
    'epub', 'mobi', 'torrent',
  ]),
  excludedSites: Object.freeze([]),
  includeCookies: true,
});

const EXTENSION_PATTERN = /^[a-z0-9]{1,10}$/;

/**
 * "zip, .7Z  tar.gz" → ["zip", "7z", "gz"]. Accepts commas, semicolons and whitespace as separators.
 * @param {string | readonly string[] | null | undefined} input
 * @returns {string[]}
 */
export function parseExtensions(input) {
  const parts = Array.isArray(input) ? input : String(input ?? '').split(/[\s,;，；、]+/);
  const out = [];
  const seen = new Set();
  for (const part of parts) {
    const ext = String(part).trim().toLowerCase().replace(/^\*?\./, '').split('.').pop() ?? '';
    if (EXTENSION_PATTERN.test(ext) && !seen.has(ext)) {
      seen.add(ext);
      out.push(ext);
    }
  }
  return out;
}

/**
 * @param {readonly unknown[] | null | undefined} input
 * @returns {string[]}
 */
export function parseSites(input) {
  if (!Array.isArray(input)) return [];
  const out = [];
  const seen = new Set();
  for (const entry of input) {
    const site = normalizeSite(typeof entry === 'string' ? entry : '');
    if (site && !seen.has(site)) {
      seen.add(site);
      out.push(site);
    }
  }
  return out;
}

/**
 * Validates whatever is in storage (possibly written by an older version) against the defaults.
 * @param {unknown} raw
 * @returns {BridgeSettings}
 */
export function normalizeSettings(raw) {
  const value = raw && typeof raw === 'object' ? /** @type {Record<string, unknown>} */ (raw) : {};
  const threshold = Number(value.thresholdBytes);
  return {
    enabled: typeof value.enabled === 'boolean' ? value.enabled : DEFAULT_SETTINGS.enabled,
    thresholdBytes: Number.isFinite(threshold) && threshold >= 0
      ? Math.min(Math.round(threshold), MAX_THRESHOLD_BYTES)
      : DEFAULT_SETTINGS.thresholdBytes,
    extensions: Array.isArray(value.extensions)
      ? parseExtensions(/** @type {string[]} */ (value.extensions))
      : [...DEFAULT_SETTINGS.extensions],
    excludedSites: parseSites(/** @type {unknown[]} */ (value.excludedSites)),
    includeCookies: typeof value.includeCookies === 'boolean' ? value.includeCookies : DEFAULT_SETTINGS.includeCookies,
  };
}

/**
 * @typedef {{ get(key: string): Promise<Record<string, unknown>>, set(items: Record<string, unknown>): Promise<void> }} StorageArea
 */

/**
 * @param {StorageArea} area `storage.local`
 * @returns {Promise<BridgeSettings>}
 */
export async function loadSettings(area) {
  const stored = await area.get(STORAGE_KEY);
  return normalizeSettings(stored?.[STORAGE_KEY]);
}

/**
 * Applies [patch] on top of the stored settings and writes the normalized result back.
 * @param {StorageArea} area
 * @param {Partial<BridgeSettings>} patch
 * @returns {Promise<BridgeSettings>}
 */
export async function updateSettings(area, patch) {
  const next = normalizeSettings({ ...(await loadSettings(area)), ...patch });
  await area.set({ [STORAGE_KEY]: next });
  return next;
}

/**
 * Megabytes as typed in the popup → bytes. Returns null for invalid input.
 * @param {string | number} megabytes
 */
export function megabytesToBytes(megabytes) {
  const value = typeof megabytes === 'number' ? megabytes : Number(String(megabytes).trim().replace(',', '.'));
  if (!Number.isFinite(value) || value < 0) return null;
  return Math.min(Math.round(value * 1024 * 1024), MAX_THRESHOLD_BYTES);
}

/** @param {number} bytes */
export function bytesToMegabytes(bytes) {
  return Math.round((bytes / (1024 * 1024)) * 100) / 100;
}
