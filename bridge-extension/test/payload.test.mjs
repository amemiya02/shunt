import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

import {
  DEEP_LINK_PREFIX,
  MAX_DEEP_LINK_LENGTH,
  PayloadTooLargeError,
  base64UrlDecode,
  base64UrlEncode,
  buildPayload,
  decodeDeepLink,
  encodeDeepLink,
  fitDeepLink,
} from '../lib/payload.js';

const vectors = JSON.parse(readFileSync(new URL('./fixtures/deeplink-vectors.json', import.meta.url), 'utf8'));

/**
 * Decodes the way IntakeParser does on Android: take the `d` query parameter, base64url-decode it
 * (padding optional), read UTF-8, parse JSON. Uses Node's own decoder, not the one under test.
 * @param {string} link
 */
function decodeLikeKotlin(link) {
  const packed = new URL(link).searchParams.get('d');
  assert.ok(packed, 'missing d parameter');
  return JSON.parse(Buffer.from(packed, 'base64url').toString('utf8'));
}

test('golden vectors encode byte-for-byte (shared with the Kotlin side)', () => {
  assert.ok(vectors.length >= 4);
  for (const vector of vectors) {
    assert.equal(encodeDeepLink(vector.payload), vector.link, vector.name);
  }
});

test('golden vectors decode with an independent base64url decoder', () => {
  for (const vector of vectors) {
    assert.deepEqual(decodeLikeKotlin(vector.link), vector.payload, vector.name);
    assert.deepEqual(decodeDeepLink(vector.link), vector.payload, vector.name);
  }
});

test('deep link uses the shunt://add?d= form with URL-safe alphabet and no padding', () => {
  for (const vector of vectors) {
    assert.ok(vector.link.startsWith(DEEP_LINK_PREFIX));
    const packed = vector.link.slice(DEEP_LINK_PREFIX.length);
    assert.match(packed, /^[A-Za-z0-9_-]+$/);
  }
  const alphabet = vectors.find((v) => v.name === 'url-safe alphabet');
  assert.match(alphabet.link, /[-_]/, 'vector must exercise the URL-safe characters');
});

test('base64url round-trips every byte value and every padding remainder', () => {
  const all = Uint8Array.from({ length: 256 }, (_, i) => i);
  for (let length = 0; length <= all.length; length += 1) {
    const slice = all.subarray(0, length);
    const encoded = base64UrlEncode(slice);
    assert.doesNotMatch(encoded, /[=+/]/);
    assert.deepEqual(base64UrlDecode(encoded), slice);
    assert.equal(encoded, Buffer.from(slice).toString('base64url'));
  }
});

test('base64UrlDecode also accepts padded input, like android.util.Base64', () => {
  assert.deepEqual(base64UrlDecode('YQ=='), Uint8Array.of(0x61));
  assert.deepEqual(base64UrlDecode('YQ'), Uint8Array.of(0x61));
});

test('round-trips unicode and large payloads', () => {
  const payload = buildPayload({
    url: 'https://example.com/%E6%96%87%E4%BB%B6.zip',
    cookie: `big=${'x'.repeat(5000)}`,
    filename: 'Ünïcødé ファイル 📦.zip',
    page: 'https://example.com/页面',
  });
  assert.deepEqual(decodeLikeKotlin(encodeDeepLink(payload)), payload);
});

test('buildPayload omits absent and blank values instead of sending null', () => {
  const payload = buildPayload({ url: 'https://a.example/f.bin', cookie: '', referer: '   ', userAgent: undefined, page: '', filename: '' });
  assert.deepEqual(payload, { url: 'https://a.example/f.bin' });
  const json = JSON.stringify(payload);
  assert.ok(!json.includes('null'));
});

test('buildPayload uses the header names IntakeParser reads', () => {
  const payload = buildPayload({ url: 'https://a.example/f.bin', cookie: 'a=1', referer: 'https://a.example/', userAgent: 'UA' });
  assert.deepEqual(payload.headers, { Cookie: 'a=1', Referer: 'https://a.example/', 'User-Agent': 'UA' });
});

test('buildPayload accepts magnet links and rejects what Shunt cannot take', () => {
  assert.equal(buildPayload({ url: 'magnet:?xt=urn:btih:abc' }).url, 'magnet:?xt=urn:btih:abc');
  for (const url of ['blob:https://a.example/1', 'data:text/plain,hi', 'ftp://a.example/f', 'javascript:alert(1)', '']) {
    assert.throws(() => buildPayload({ url }), TypeError, url);
  }
});

test('fitDeepLink keeps cookies when the link fits', () => {
  const payload = buildPayload({ url: 'https://a.example/f.bin', cookie: 'a=1', referer: 'https://a.example/' });
  const { link, droppedCookies } = fitDeepLink(payload);
  assert.equal(droppedCookies, false);
  assert.equal(decodeLikeKotlin(link).headers.Cookie, 'a=1');
});

test('fitDeepLink drops cookies first when the link is too long', () => {
  const payload = buildPayload({
    url: 'https://a.example/f.bin',
    cookie: `huge=${'c'.repeat(MAX_DEEP_LINK_LENGTH)}`,
    referer: 'https://a.example/',
    userAgent: 'UA',
  });
  const { link, droppedCookies } = fitDeepLink(payload);
  assert.equal(droppedCookies, true);
  assert.ok(link.length <= MAX_DEEP_LINK_LENGTH);
  assert.deepEqual(decodeLikeKotlin(link), { url: 'https://a.example/f.bin', headers: { Referer: 'https://a.example/', 'User-Agent': 'UA' } });
  assert.ok(payload.headers?.Cookie, 'input payload is not mutated');
});

test('fitDeepLink removes the headers object entirely when Cookie was its only entry', () => {
  const payload = buildPayload({ url: 'https://a.example/f.bin', cookie: 'x'.repeat(200) });
  const { link, droppedCookies } = fitDeepLink(payload, 150);
  assert.equal(droppedCookies, true);
  assert.deepEqual(decodeLikeKotlin(link), { url: 'https://a.example/f.bin' });
});

test('fitDeepLink throws when even the cookie-less link is too long', () => {
  const longUrl = `https://a.example/${'p'.repeat(MAX_DEEP_LINK_LENGTH)}`;
  assert.throws(() => fitDeepLink(buildPayload({ url: longUrl, cookie: 'a=1' })), PayloadTooLargeError);
  assert.throws(() => fitDeepLink(buildPayload({ url: longUrl })), PayloadTooLargeError);
});

test('decodeDeepLink rejects other schemes', () => {
  assert.throws(() => decodeDeepLink('https://example.com/?d=e30'), TypeError);
});
