import { api } from './platform.js';

/**
 * @param {string} key
 * @param {string | string[]} [substitutions]
 */
export function t(key, substitutions) {
  return api.i18n.getMessage(key, substitutions) || key;
}

/**
 * Fills `data-i18n="key"` (text) and `data-i18n-attr="attr:key;attr2:key2"` (attributes) under [root].
 * @param {ParentNode} root
 */
export function localize(root) {
  for (const el of root.querySelectorAll('[data-i18n]')) {
    el.textContent = t(/** @type {string} */ (el.getAttribute('data-i18n')));
  }
  for (const el of root.querySelectorAll('[data-i18n-attr]')) {
    for (const pair of /** @type {string} */ (el.getAttribute('data-i18n-attr')).split(';')) {
      const [attr, key] = pair.split(':').map((s) => s.trim());
      if (attr && key) el.setAttribute(attr, t(key));
    }
  }
  const lang = api.i18n.getUILanguage?.();
  if (lang) document.documentElement.lang = lang;
}
