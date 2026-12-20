import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  contentLength,
  decideDownload,
  decideResponse,
  extensionOf,
  filenameFromUrl,
  headerValue,
  isRenderableMime,
  mimeOf,
  parseContentDisposition,
} from '../lib/decide.js';
import { DEFAULT_SETTINGS, normalizeSettings } from '../lib/settings.js';

const MB = 1024 * 1024;
const settings = normalizeSettings({ ...DEFAULT_SETTINGS, thresholdBytes: MB });

/**
 * @param {Record<string, string>} headers
 * @param {Partial<{ url: string, method: string, type: string, statusCode: number, pageUrl: string }>} [overrides]
 */
function response(headers, overrides = {}) {
  return {
    url: 'https://files.example.com/download',
    method: 'GET',
    type: 'main_frame',
    statusCode: 200,
    responseHeaders: Object.entries(headers).map(([name, value]) => ({ name, value })),
    pageUrl: 'https://www.example.com/page',
    ...overrides,
  };
}

test('headerValue is case-insensitive for arrays and objects', () => {
  assert.equal(headerValue([{ name: 'Content-Type', value: 'a' }], 'content-type'), 'a');
  assert.equal(headerValue({ 'CONTENT-LENGTH': '5' }, 'Content-Length'), '5');
  assert.equal(headerValue([], 'x'), undefined);
  assert.equal(headerValue([{ name: 'X-Binary' }], 'x-binary'), '');
});

test('mimeOf strips parameters and lower-cases', () => {
  assert.equal(mimeOf({ 'Content-Type': 'Application/ZIP; charset=binary' }), 'application/zip');
  assert.equal(mimeOf({}), '');
});

test('contentLength reads Content-Length and the Content-Range total for 206', () => {
  assert.equal(contentLength({ 'Content-Length': '12345' }), 12345);
  assert.equal(contentLength({ 'Content-Length': 'nope' }), -1);
  assert.equal(contentLength({}), -1);
  assert.equal(contentLength({ 'Content-Range': 'bytes 0-99/5000', 'Content-Length': '100' }, 206), 5000);
  assert.equal(contentLength({ 'Content-Range': 'bytes 0-99/*' }, 206), -1);
});

test('parseContentDisposition: type and filename forms', () => {
  assert.deepEqual(parseContentDisposition('attachment; filename="report.pdf"'), { attachment: true, filename: 'report.pdf' });
  assert.deepEqual(parseContentDisposition('inline; filename=photo.jpg'), { attachment: false, filename: 'photo.jpg' });
  assert.deepEqual(parseContentDisposition('attachment'), { attachment: true, filename: '' });
  assert.deepEqual(parseContentDisposition(''), { attachment: false, filename: '' });
  assert.deepEqual(parseContentDisposition(undefined), { attachment: false, filename: '' });
  assert.equal(parseContentDisposition('ATTACHMENT;FILENAME=a.zip').filename, 'a.zip');
});

test('parseContentDisposition: Gecko treats a bare filename= header as inline, unknown types as attachment', () => {
  assert.equal(parseContentDisposition('filename="x.zip"').attachment, false);
  assert.equal(parseContentDisposition('form-data; name="f"').attachment, true);
});

test('parseContentDisposition: filename* (RFC 8187) wins and decodes UTF-8', () => {
  const header = `attachment; filename="fallback.zip"; filename*=UTF-8''%E6%96%87%E4%BB%B6%20%F0%9F%93%A6.zip`;
  assert.equal(parseContentDisposition(header).filename, '文件 📦.zip');
  assert.equal(parseContentDisposition("attachment; filename*=iso-8859-1'en'%A3%20rates.txt").filename, '£ rates.txt');
  assert.equal(parseContentDisposition("attachment; filename*=UTF-8''bad%ZZ; filename=ok.txt").filename, 'ok.txt');
});

test('parseContentDisposition: quoted escapes, percent-encoding and raw UTF-8 bytes', () => {
  assert.equal(parseContentDisposition('attachment; filename="a \\"b\\".txt"').filename, 'a "b".txt');
  assert.equal(parseContentDisposition('attachment; filename="%E4%B8%AD.txt"').filename, '中.txt');
  const latin1View = String.fromCharCode(...new TextEncoder().encode('中文.txt'));
  assert.equal(parseContentDisposition(`attachment; filename="${latin1View}"`).filename, '中文.txt');
  assert.equal(parseContentDisposition('attachment; filename="café.txt"').filename, 'café.txt');
});

test('parseContentDisposition: strips directories and control characters', () => {
  assert.equal(parseContentDisposition('attachment; filename="../../etc/passwd"').filename, 'passwd');
  assert.equal(parseContentDisposition('attachment; filename=C:\\temp\\evil.exe').filename, 'evil.exe');
  assert.equal(parseContentDisposition('attachment; filename="dir\\\\evil.exe"').filename, 'evil.exe', 'quoted-pair backslash');
  assert.equal(parseContentDisposition('attachment; filename="a\u0001b.txt"').filename, 'ab.txt');
  assert.equal(parseContentDisposition('attachment; filename="..."').filename, '');
});

test('filenameFromUrl and extensionOf', () => {
  assert.equal(filenameFromUrl('https://a.example/dir/My%20File.tar.gz?x=1#y'), 'My File.tar.gz');
  assert.equal(filenameFromUrl('https://a.example/dir/'), '');
  assert.equal(filenameFromUrl('https://a.example/%E0%A4%A'), '%E0%A4%A');
  assert.equal(filenameFromUrl('not a url'), '');
  assert.equal(extensionOf('My File.tar.gz'), 'gz');
  assert.equal(extensionOf('ARCHIVE.ZIP'), 'zip');
  assert.equal(extensionOf('noext'), '');
  assert.equal(extensionOf('weird.verylongext'), '');
});

test('isRenderableMime', () => {
  for (const mime of ['text/html', 'text/plain', 'image/png', 'video/mp4', 'audio/mpeg', 'application/pdf', 'application/json', 'application/xhtml+xml']) {
    assert.equal(isRenderableMime(mime), true, mime);
  }
  for (const mime of ['application/octet-stream', 'application/zip', 'application/vnd.android.package-archive', 'application/x-bittorrent', 'application/vnd.apple.mpegurl', 'font/woff2', '']) {
    assert.equal(isRenderableMime(mime), false, mime);
  }
});

test('intercepts attachments regardless of type', () => {
  const d = decideResponse(response({ 'Content-Disposition': 'attachment; filename="notes.html"', 'Content-Type': 'text/html', 'Content-Length': String(2 * MB) }), settings);
  assert.deepEqual(d, { intercept: true, reason: 'attachment', filename: 'notes.html', size: 2 * MB, mime: 'text/html' });
});

test('intercepts non-renderable types', () => {
  const d = decideResponse(response({ 'Content-Type': 'application/octet-stream' }, { url: 'https://files.example.com/get?id=1' }), settings);
  assert.equal(d.intercept, true);
  assert.equal(d.reason, 'mime');
  assert.equal(d.size, -1, 'unknown size is intercepted');
});

test('intercepts renderable media only when the extension is listed', () => {
  const video = response({ 'Content-Type': 'video/mp4', 'Content-Length': String(50 * MB) }, { url: 'https://cdn.example.com/movie.mp4' });
  assert.equal(decideResponse(video, settings).reason, 'extension');
  const notListed = normalizeSettings({ ...settings, extensions: ['zip'] });
  assert.deepEqual(
    { intercept: decideResponse(video, notListed).intercept, reason: decideResponse(video, notListed).reason },
    { intercept: false, reason: 'renderable' },
  );
});

test('never intercepts ordinary pages, even with a listed extension in the URL', () => {
  assert.equal(decideResponse(response({ 'Content-Type': 'text/html; charset=utf-8' }, { url: 'https://a.example/' }), settings).reason, 'html');
  assert.equal(decideResponse(response({ 'Content-Type': 'text/html' }, { url: 'https://a.example/latest.zip' }), settings).reason, 'html');
  assert.equal(decideResponse(response({ 'Content-Type': 'image/png' }, { url: 'https://a.example/a.png' }), settings).intercept, false);
  assert.equal(decideResponse(response({}, { url: 'https://a.example/readme' }), settings).intercept, false);
});

test('size threshold applies only when the size is known', () => {
  const small = response({ 'Content-Type': 'application/zip', 'Content-Length': String(MB - 1) });
  assert.equal(decideResponse(small, settings).reason, 'small');
  const exact = response({ 'Content-Type': 'application/zip', 'Content-Length': String(MB) });
  assert.equal(decideResponse(exact, settings).intercept, true);
  const unknown = response({ 'Content-Type': 'application/zip' });
  assert.equal(decideResponse(unknown, settings).intercept, true);
  const zero = normalizeSettings({ ...settings, thresholdBytes: 0 });
  assert.equal(decideResponse(response({ 'Content-Type': 'application/zip', 'Content-Length': '1' }), zero).intercept, true);
  const ranged = response({ 'Content-Type': 'application/zip', 'Content-Range': 'bytes 0-0/10', 'Content-Length': String(10 * MB) }, { statusCode: 206 });
  assert.equal(decideResponse(ranged, settings).reason, 'small');
});

test('respects the master switch, method, type, status and scheme', () => {
  const zip = { 'Content-Type': 'application/zip' };
  assert.equal(decideResponse(response(zip), normalizeSettings({ ...settings, enabled: false })).reason, 'disabled');
  assert.equal(decideResponse(response(zip, { method: 'POST' }), settings).reason, 'method');
  assert.equal(decideResponse(response(zip, { type: 'xmlhttprequest' }), settings).reason, 'type');
  assert.equal(decideResponse(response(zip, { type: 'sub_frame' }), settings).intercept, true);
  for (const statusCode of [204, 301, 304, 404, 500]) {
    assert.equal(decideResponse(response(zip, { statusCode }), settings).reason, 'status', String(statusCode));
  }
  assert.equal(decideResponse(response(zip, { statusCode: 206 }), settings).intercept, true);
  assert.equal(decideResponse(response(zip, { url: 'ftp://a.example/f.zip' }), settings).reason, 'scheme');
});

test('site exclusion matches the file host or the page host, including sub-domains', () => {
  const zip = { 'Content-Type': 'application/zip' };
  const excluded = normalizeSettings({ ...settings, excludedSites: ['example.com'] });
  assert.equal(decideResponse(response(zip), excluded).reason, 'excluded');
  assert.equal(decideResponse(response(zip, { url: 'https://cdn.other.net/f.zip' }), excluded).reason, 'excluded', 'page host');
  assert.equal(decideResponse(response(zip, { url: 'https://cdn.other.net/f.zip', pageUrl: 'https://notexample.com/' }), excluded).intercept, true);
});

test('decideDownload: browser-started downloads', () => {
  const item = { url: 'https://a.example/f', finalUrl: 'https://cdn.a.example/f.zip', referrer: 'https://www.a.example/page', filename: '', mime: 'application/zip', totalBytes: 5 * MB, fileSize: 0 };
  assert.deepEqual(decideDownload(item, settings), { intercept: true, reason: 'download', filename: 'f.zip', size: 5 * MB, mime: 'application/zip' });
  assert.equal(decideDownload({ ...item, totalBytes: 10 }, settings).reason, 'small');
  assert.equal(decideDownload({ ...item, totalBytes: 0, fileSize: 0 }, settings).intercept, true, 'unknown size');
  assert.equal(decideDownload({ ...item, url: 'blob:https://a.example/x', finalUrl: 'blob:https://a.example/x' }, settings).reason, 'scheme');
  assert.equal(decideDownload({ ...item, finalUrl: 'data:application/zip;base64,AA' }, settings).reason, 'scheme');
  assert.equal(decideDownload(item, normalizeSettings({ ...settings, enabled: false })).reason, 'disabled');
  assert.equal(decideDownload(item, normalizeSettings({ ...settings, excludedSites: ['a.example'] })).reason, 'excluded');
  assert.equal(decideDownload({ ...item, filename: '/storage/emulated/0/Download/Real Name.zip' }, settings).filename, 'Real Name.zip');
});
