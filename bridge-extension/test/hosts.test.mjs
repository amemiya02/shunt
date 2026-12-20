import { test } from 'node:test';
import assert from 'node:assert/strict';

import { defaultReferrer, hostOf, isExcluded, matchesSite, normalizeSite, siteForHost } from '../lib/hosts.js';

test('hostOf', () => {
  assert.equal(hostOf('https://WWW.Example.COM./path'), 'www.example.com');
  assert.equal(hostOf('http://[::1]:8080/'), '[::1]');
  assert.equal(hostOf('about:blank'), '');
  assert.equal(hostOf(''), '');
  assert.equal(hostOf(undefined), '');
  assert.equal(hostOf('not a url'), '');
});

test('normalizeSite accepts hosts, wildcards, URLs and IDNs', () => {
  assert.equal(normalizeSite('Example.com'), 'example.com');
  assert.equal(normalizeSite('  *.example.com '), 'example.com');
  assert.equal(normalizeSite('.example.com'), 'example.com');
  assert.equal(normalizeSite('https://www.example.com/some/path?q=1'), 'www.example.com');
  assert.equal(normalizeSite('example.com:8443'), 'example.com');
  assert.equal(normalizeSite('例子.测试'), 'xn--fsqu00a.xn--0zwm56d');
  assert.equal(normalizeSite('192.168.1.10'), '192.168.1.10');
});

test('normalizeSite rejects junk', () => {
  for (const junk of ['', '   ', 'a b', 'http://', '*', 'exa*mple.com', null, undefined, 42]) {
    assert.equal(normalizeSite(/** @type {any} */ (junk)), '', String(junk));
  }
});

test('siteForHost drops a leading www. but keeps short hosts intact', () => {
  assert.equal(siteForHost('www.example.com'), 'example.com');
  assert.equal(siteForHost('files.example.com'), 'files.example.com');
  assert.equal(siteForHost('www.com'), 'www.com');
});

test('matchesSite matches the host and its sub-domains only', () => {
  assert.equal(matchesSite('example.com', 'example.com'), true);
  assert.equal(matchesSite('a.b.example.com', 'example.com'), true);
  assert.equal(matchesSite('notexample.com', 'example.com'), false);
  assert.equal(matchesSite('example.com.evil.net', 'example.com'), false);
  assert.equal(matchesSite('', 'example.com'), false);
  assert.equal(matchesSite('example.com', ''), false);
});

test('isExcluded checks every involved host', () => {
  assert.equal(isExcluded(['cdn.files.net', 'www.example.com'], ['example.com']), true);
  assert.equal(isExcluded(['cdn.files.net', undefined, ''], ['example.com']), false);
  assert.equal(isExcluded(['example.com'], []), false);
});

test('defaultReferrer follows strict-origin-when-cross-origin', () => {
  assert.equal(defaultReferrer('https://a.example/dir/page?q=1#frag', 'https://a.example/file.zip'), 'https://a.example/dir/page?q=1');
  assert.equal(defaultReferrer('https://a.example/dir/page', 'https://cdn.b.example/file.zip'), 'https://a.example/');
  assert.equal(defaultReferrer('https://a.example/page', 'http://a.example/file.zip'), '', 'no referrer on downgrade');
  assert.equal(defaultReferrer('http://a.example/page', 'https://a.example/file.zip'), 'http://a.example/');
  assert.equal(defaultReferrer('https://user:pw@a.example/page', 'https://a.example/f'), 'https://a.example/page');
  assert.equal(defaultReferrer(undefined, 'https://a.example/f'), '');
  assert.equal(defaultReferrer('about:blank', 'https://a.example/f'), '');
  assert.equal(defaultReferrer('moz-extension://abc/popup.html', 'https://a.example/f'), '');
});
