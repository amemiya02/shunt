import { api, ALL_URLS, hasHostAccess } from '../lib/platform.js';
import { localize, t } from '../lib/i18n.js';
import {
  DEFAULT_SETTINGS,
  bytesToMegabytes,
  loadSettings,
  megabytesToBytes,
  parseExtensions,
  updateSettings,
} from '../lib/settings.js';
import { hostOf, matchesSite, normalizeSite, siteForHost } from '../lib/hosts.js';
import { extractLinks, isHttpUrl, isSupportedUrl } from '../lib/links.js';

/** @typedef {import('../lib/settings.js').BridgeSettings} BridgeSettings */

/** @param {string} id */
const $ = (id) => /** @type {any} */ (document.getElementById(id));

localize(document);

const area = api.storage.local;
/** @type {BridgeSettings} */
let settings = await loadSettings(area);
const [tab] = await api.tabs.query({ active: true, currentWindow: true }).catch(() => []);
const state = await api.runtime.sendMessage({ type: 'popup:state' }).catch(() => null);
const tabHost = isHttpUrl(tab?.url) ? hostOf(tab.url) : '';

let statusTimer = 0;

/** @param {string} text */
function flash(text) {
  const status = $('status');
  status.textContent = text;
  clearTimeout(statusTimer);
  statusTimer = window.setTimeout(() => {
    status.textContent = '';
  }, 1800);
}

/** @param {Partial<BridgeSettings>} patch */
async function save(patch) {
  settings = await updateSettings(area, patch);
  render();
  flash(t('saved'));
}

function renderSites() {
  const list = $('excludedList');
  list.replaceChildren();
  for (const site of settings.excludedSites) {
    const item = document.createElement('li');
    const label = document.createElement('span');
    label.textContent = site;
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.textContent = '×';
    remove.setAttribute('aria-label', t('excludeRemove', site));
    remove.addEventListener('click', () => {
      save({ excludedSites: settings.excludedSites.filter((s) => s !== site) });
    });
    item.append(label, remove);
    list.append(item);
  }
  $('excludedEmpty').hidden = settings.excludedSites.length > 0;
}

function render() {
  $('enabled').checked = settings.enabled;
  $('includeCookies').checked = settings.includeCookies;
  if (document.activeElement !== $('threshold')) $('threshold').value = String(bytesToMegabytes(settings.thresholdBytes));
  if (document.activeElement !== $('extensions')) $('extensions').value = settings.extensions.join(', ');
  if (tabHost) {
    $('siteCard').hidden = false;
    $('siteTitle').textContent = t('siteTitle', tabHost);
    $('siteEnabled').checked = !settings.excludedSites.some((site) => matchesSite(tabHost, site));
  }
  renderSites();
}

/**
 * @param {string} url
 * @param {{ page?: string }} [extra]
 */
async function send(url, extra = {}) {
  const error = $('sendError');
  error.hidden = true;
  const result = await api.runtime.sendMessage({
    type: 'popup:send',
    url,
    page: extra.page,
    tabId: tab?.id,
    incognito: tab?.incognito === true,
  }).catch(() => null);
  if (result?.ok) {
    window.close();
    return;
  }
  error.textContent = t(result?.error === 'unsupported' ? 'errorUnsupported' : 'errorSendFailed');
  error.hidden = false;
}

$('enabled').addEventListener('change', (/** @type {Event} */ e) => {
  save({ enabled: /** @type {HTMLInputElement} */ (e.target).checked });
});

$('includeCookies').addEventListener('change', (/** @type {Event} */ e) => {
  save({ includeCookies: /** @type {HTMLInputElement} */ (e.target).checked });
});

$('threshold').addEventListener('change', (/** @type {Event} */ e) => {
  const bytes = megabytesToBytes(/** @type {HTMLInputElement} */ (e.target).value);
  if (bytes === null) {
    render();
    return;
  }
  save({ thresholdBytes: bytes });
});

$('extensions').addEventListener('change', (/** @type {Event} */ e) => {
  save({ extensions: parseExtensions(/** @type {HTMLTextAreaElement} */ (e.target).value) });
});

$('resetExtensions').addEventListener('click', () => {
  $('extensions').value = DEFAULT_SETTINGS.extensions.join(', ');
  save({ extensions: [...DEFAULT_SETTINGS.extensions] });
});

$('siteEnabled').addEventListener('change', (/** @type {Event} */ e) => {
  const catchHere = /** @type {HTMLInputElement} */ (e.target).checked;
  const excludedSites = catchHere
    ? settings.excludedSites.filter((site) => !matchesSite(tabHost, site))
    : [...settings.excludedSites, siteForHost(tabHost)];
  save({ excludedSites });
});

$('excludeForm').addEventListener('submit', (/** @type {Event} */ e) => {
  e.preventDefault();
  const input = $('excludeInput');
  const site = normalizeSite(input.value);
  if (!site) {
    flash(t('excludeInvalid'));
    return;
  }
  input.value = '';
  save({ excludedSites: [...settings.excludedSites, site] });
});

$('sendTab').disabled = !isSupportedUrl(tab?.url);
$('sendTab').addEventListener('click', () => {
  send(tab.url, { page: tab.url });
});

$('pasteForm').addEventListener('submit', (/** @type {Event} */ e) => {
  e.preventDefault();
  const text = String($('pasteInput').value).trim();
  const url = extractLinks(text)[0] ?? text;
  if (!isSupportedUrl(url)) {
    $('sendError').textContent = t('errorNoLinkInText');
    $('sendError').hidden = false;
    return;
  }
  send(url);
});

$('grant').addEventListener('click', async () => {
  try {
    if (await api.permissions.request(ALL_URLS)) $('access').hidden = true;
  } catch {
    flash(t('accessDenied'));
  }
});

$('access').hidden = await hasHostAccess();
$('manualOnly').hidden = !state || state.catchMode !== 'none';

render();
