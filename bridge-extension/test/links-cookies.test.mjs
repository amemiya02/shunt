import { test } from 'node:test';
import assert from 'node:assert/strict';

import { extractLinks, isSupportedUrl } from '../lib/links.js';
import { cookieHeaderFor, firstPartyMatches, joinCookies, storeIdFor } from '../lib/cookies.js';

test('extractLinks mirrors Links.extract in the app', () => {
  const text = 'see https://a.example/f.zip. Also (magnet:?xt=urn:btih:abcdef1234) and https://a.example/f.zip, http://b.example/x?y=1!';
  assert.deepEqual(extractLinks(text), [
    'https://a.example/f.zip',
    'magnet:?xt=urn:btih:abcdef1234',
    'http://b.example/x?y=1',
  ]);
  assert.deepEqual(extractLinks('地址 https://a.example/文件.zip， 谢谢'), ['https://a.example/文件.zip']);
  assert.deepEqual(extractLinks('https://a.example/f.zip。还有'), ['https://a.example/f.zip。还有'], 'like the app, glued CJK text stays');
  assert.deepEqual(extractLinks('http://a.b'), [], 'shorter than 11 characters');
  assert.deepEqual(extractLinks(''), []);
  assert.deepEqual(extractLinks(null), []);
});

test('isSupportedUrl matches IntakeParser.isSupported', () => {
  assert.equal(isSupportedUrl('HTTPS://a.example/'), true);
  assert.equal(isSupportedUrl('magnet:?xt=urn:btih:1'), true);
  assert.equal(isSupportedUrl('blob:https://a.example/1'), false);
  assert.equal(isSupportedUrl('ftp://a.example/'), false);
  assert.equal(isSupportedUrl(undefined), false);
});

test('joinCookies keeps API order and handles nameless cookies', () => {
  assert.equal(joinCookies([{ name: 'a', value: '1' }, { name: 'b', value: 'x=y' }, { name: '', value: 'bare' }]), 'a=1; b=x=y; bare');
  assert.equal(joinCookies([]), '');
});

test('firstPartyMatches', () => {
  assert.equal(firstPartyMatches('', 'a.example.com'), true);
  assert.equal(firstPartyMatches(undefined, 'a.example.com'), true);
  assert.equal(firstPartyMatches('example.com', 'a.example.com'), true);
  assert.equal(firstPartyMatches('other.com', 'a.example.com'), false);
});

test('cookieHeaderFor queries the right store and joins the result', async () => {
  /** @type {unknown[]} */
  const calls = [];
  const api = {
    cookies: {
      async getAll(/** @type {unknown} */ query) {
        calls.push(query);
        return [{ name: 'sid', value: 'abc' }, { name: 'lang', value: 'zh' }];
      },
    },
  };
  assert.equal(await cookieHeaderFor(api, 'https://a.example/f', { storeId: 'firefox-private' }), 'sid=abc; lang=zh');
  assert.deepEqual(calls, [{ url: 'https://a.example/f', storeId: 'firefox-private' }]);
});

test('cookieHeaderFor retries under first-party isolation and filters by top-level site', async () => {
  /** @type {any[]} */
  const calls = [];
  const api = {
    cookies: {
      async getAll(/** @type {any} */ query) {
        calls.push(query);
        if (!('firstPartyDomain' in query)) {
          throw new Error("First-Party Isolation is enabled, but the required 'firstPartyDomain' attribute was not set.");
        }
        return [
          { name: 'mine', value: '1', firstPartyDomain: 'example.com' },
          { name: 'theirs', value: '2', firstPartyDomain: 'tracker.net' },
          { name: 'plain', value: '3', firstPartyDomain: '' },
        ];
      },
    },
  };
  assert.equal(await cookieHeaderFor(api, 'https://cdn.example.com/f', { topHost: 'www.example.com' }), 'mine=1; plain=3');
  assert.equal(calls[1].firstPartyDomain, null);
});

test('cookieHeaderFor degrades to no cookies', async () => {
  assert.equal(await cookieHeaderFor({}, 'https://a.example/f'), '');
  const failing = { cookies: { async getAll() { throw new Error('Permission denied'); } } };
  assert.equal(await cookieHeaderFor(failing, 'https://a.example/f'), '');
});

test('storeIdFor finds the tab store, then the private store, else the default', async () => {
  const api = {
    cookies: {
      async getAllCookieStores() {
        return [
          { id: 'firefox-default', tabIds: [1, 2] },
          { id: 'firefox-private', tabIds: [7], incognito: true },
        ];
      },
    },
  };
  assert.equal(await storeIdFor(api, 7), 'firefox-private');
  assert.equal(await storeIdFor(api, 2), 'firefox-default');
  assert.equal(await storeIdFor(api, undefined, true), 'firefox-private');
  assert.equal(await storeIdFor(api, 99), undefined);
  assert.equal(await storeIdFor({}, 1), undefined);
});
