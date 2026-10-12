import test from 'node:test';
import assert from 'node:assert/strict';
import { translations, translate, resolveLocale } from '../src/i18n.ts';

test('Chinese and English translate every UI message with no blanks', () => {
  const enKeys = Object.keys(translations['en-US']).sort();
  const zhKeys = Object.keys(translations['zh-CN']).sort();
  assert.deepEqual(enKeys, zhKeys);
  assert.ok(enKeys.length >= 40);
  for (const key of enKeys) {
    assert.ok(translations['en-US'][key]?.trim());
    assert.ok(translations['zh-CN'][key]?.trim());
  }
});

test('language preference and browser language fallback', () => {
  assert.equal(resolveLocale('zh-CN', ['en-US']), 'zh-CN');
  assert.equal(resolveLocale('en-US', ['zh-CN']), 'en-US');
  assert.equal(resolveLocale('invalid', ['zh-TW', 'en-US']), 'zh-CN');
  assert.equal(resolveLocale(null, ['ja-JP', 'en-US']), 'en-US');
  assert.equal(resolveLocale(null, ['en-US', 'zh-CN']), 'en-US');
  assert.equal(resolveLocale(null, []), 'en-US');
  assert.equal(translate('zh-CN', 'signIn'), '登录');
  assert.equal(translate('en-US', 'signIn'), 'Sign in');
});
