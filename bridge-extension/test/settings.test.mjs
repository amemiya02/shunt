import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  DEFAULT_SETTINGS,
  MAX_THRESHOLD_BYTES,
  STORAGE_KEY,
  bytesToMegabytes,
  loadSettings,
  megabytesToBytes,
  normalizeSettings,
  parseExtensions,
  updateSettings,
} from '../lib/settings.js';

/** In-memory stand-in for storage.local. */
function memoryArea(initial = {}) {
  /** @type {Record<string, unknown>} */
  const data = structuredClone(initial);
  return {
    data,
    async get(/** @type {string} */ key) {
      return key in data ? { [key]: structuredClone(data[key]) } : {};
    },
    async set(/** @type {Record<string, unknown>} */ items) {
      Object.assign(data, structuredClone(items));
    },
  };
}

test('defaults are valid and normalize to themselves', () => {
  assert.deepEqual(normalizeSettings(DEFAULT_SETTINGS), { ...DEFAULT_SETTINGS, extensions: [...DEFAULT_SETTINGS.extensions], excludedSites: [] });
  assert.equal(DEFAULT_SETTINGS.includeCookies, true, 'cookies are on by default');
  assert.equal(DEFAULT_SETTINGS.enabled, true);
});

test('normalizeSettings repairs bad stored values', () => {
  const fixed = normalizeSettings({
    enabled: 'yes',
    thresholdBytes: -5,
    extensions: ['ZIP', '.7z', 'zip', 'bad ext', 'toolongextension'],
    excludedSites: ['Example.com', 'example.com', '', 42, 'https://www.other.net/x'],
    includeCookies: 0,
  });
  assert.deepEqual(fixed, {
    enabled: true,
    thresholdBytes: DEFAULT_SETTINGS.thresholdBytes,
    extensions: ['zip', '7z'],
    excludedSites: ['example.com', 'www.other.net'],
    includeCookies: true,
  });
  assert.equal(normalizeSettings({ thresholdBytes: 1e20 }).thresholdBytes, MAX_THRESHOLD_BYTES);
  assert.equal(normalizeSettings({ thresholdBytes: 1.6 }).thresholdBytes, 2);
  assert.deepEqual(normalizeSettings(null).extensions, [...DEFAULT_SETTINGS.extensions]);
  assert.deepEqual(normalizeSettings({ extensions: [] }).extensions, [], 'an emptied list stays empty');
});

test('parseExtensions accepts the ways people type lists', () => {
  assert.deepEqual(parseExtensions('zip, .RAR;7z  *.iso\ntar.gz，mp4、mkv'), ['zip', 'rar', '7z', 'iso', 'gz', 'mp4', 'mkv']);
  assert.deepEqual(parseExtensions(''), []);
  assert.deepEqual(parseExtensions(undefined), []);
});

test('megabytes conversions', () => {
  assert.equal(megabytesToBytes('1'), 1024 * 1024);
  assert.equal(megabytesToBytes('0,5'), 512 * 1024);
  assert.equal(megabytesToBytes(0), 0);
  assert.equal(megabytesToBytes('-1'), null);
  assert.equal(megabytesToBytes('abc'), null);
  assert.equal(bytesToMegabytes(1024 * 1024), 1);
  assert.equal(bytesToMegabytes(1536 * 1024), 1.5);
});

test('loadSettings / updateSettings go through one normalized storage key', async () => {
  const area = memoryArea();
  assert.deepEqual(await loadSettings(area), normalizeSettings(undefined));
  const next = await updateSettings(area, { thresholdBytes: 0, excludedSites: ['WWW.Example.com'] });
  assert.equal(next.thresholdBytes, 0);
  assert.deepEqual(next.excludedSites, ['www.example.com']);
  assert.deepEqual(area.data[STORAGE_KEY], next);
  assert.deepEqual(await loadSettings(area), next);
});
