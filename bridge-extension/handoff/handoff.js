import { api } from '../lib/platform.js';
import { localize, t } from '../lib/i18n.js';
import { hostOf } from '../lib/hosts.js';

/**
 * Helper tab. It navigates itself to the shunt:// deep link; Android hands that to Shunt and
 * leaves this page in place, so the page can close the tab once the user is back — or offer
 * fallbacks if nothing happened.
 */

const CLOSE_DELAY_MS = 2500;

const token = location.hash.slice(1);
/** @param {string} id */
const $ = (id) => /** @type {HTMLElement} */ (document.getElementById(id));

const title = $('title');
const subject = $('subject');
const message = $('message');
const openLink = /** @type {HTMLAnchorElement} */ ($('open'));
const keepButton = $('keep');
const browserButton = $('browser');
const closeButton = $('close');

localize(document);

/** @type {{ link?: string, url?: string, filename?: string, droppedCookies?: boolean, error?: string } | null} */
let entry = null;
try {
  entry = token ? await api.runtime.sendMessage({ type: 'handoff:get', token }) : null;
} catch {
  entry = null;
}

let attempted = false;
let away = false;
let finishing = false;
let closeTimer = 0;

async function finish() {
  if (finishing) return;
  finishing = true;
  try {
    await api.runtime.sendMessage({ type: 'handoff:done', token });
  } catch {
    window.close();
  }
}

function launch() {
  if (!entry?.link) return;
  attempted = true;
  sessionStorage.setItem(`attempted:${token}`, '1');
  location.assign(entry.link);
}

function showSent() {
  title.textContent = t('handoffSent');
  message.textContent = t('handoffClosing');
  keepButton.hidden = false;
  clearTimeout(closeTimer);
  closeTimer = window.setTimeout(finish, CLOSE_DELAY_MS);
}

function render() {
  if (!entry) {
    title.textContent = t('handoffExpired');
    message.textContent = t('handoffExpiredHint');
    return;
  }
  subject.textContent = entry.filename || hostOf(entry.url) || '';
  if (entry.error) {
    title.textContent = t('handoffFailed');
    message.textContent = t(entry.error === 'tooLong' ? 'errorTooLong' : entry.error === 'noLink' ? 'errorNoLink' : 'errorUnsupported');
    browserButton.hidden = !entry.url;
    return;
  }
  title.textContent = t('handoffOpening');
  $('cookieNotice').hidden = !entry.droppedCookies;
  $('help').hidden = false;
  openLink.href = /** @type {string} */ (entry.link);
  openLink.hidden = false;
  browserButton.hidden = !entry.url;
}

render();

openLink.addEventListener('click', () => {
  attempted = true;
});

keepButton.addEventListener('click', () => {
  clearTimeout(closeTimer);
  keepButton.hidden = true;
  attempted = false;
  title.textContent = t('handoffOpening');
  message.textContent = '';
});

browserButton.addEventListener('click', async () => {
  clearTimeout(closeTimer);
  attempted = false;
  const result = await api.runtime.sendMessage({ type: 'handoff:bypass', token }).catch(() => null);
  if (!result?.ok) return;
  keepButton.hidden = true;
  title.textContent = t('handoffInBrowserStarted');
  message.textContent = '';
  location.assign(result.url);
});

closeButton.addEventListener('click', () => {
  finish();
});

// Shunt in front (opaque activity): the page is hidden, so the job is done.
document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    if (attempted) finish();
  } else if (away) {
    away = false;
    showSent();
  }
});

// Shunt's sheet over the browser, or the browser's own "Open in app?" prompt: focus leaves without
// hiding the page. Close only once focus comes back, after a pause the user can cancel.
window.addEventListener('blur', () => {
  if (attempted) away = true;
});
window.addEventListener('focus', () => {
  if (!away) return;
  away = false;
  showSent();
});

const navigation = /** @type {PerformanceNavigationTiming | undefined} */ (performance.getEntriesByType('navigation')[0]);
const alreadyTried = sessionStorage.getItem(`attempted:${token}`) === '1' || navigation?.type === 'back_forward';
if (entry?.link && !alreadyTried) {
  requestAnimationFrame(() => setTimeout(launch, 0));
}
