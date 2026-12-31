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

test('audio rates cover Fun-ASR and metered uploads in both locales', () => {
  assert.equal(translate('en-US', 'llmPriceAudioPerSecond'), 'Input audio per second (Fun-ASR and metered uploads)');
  assert.equal(translate('zh-CN', 'llmPriceAudioPerSecond'), '输入音频每秒单价（Fun-ASR 与按时长计费的上传）');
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

test('sign-in and first-use journeys share the AI Gateway identity in both locales', () => {
  for (const locale of ['en-US', 'zh-CN']) {
    assert.equal(translate(locale, 'footer'), 'Clever · AI Gateway');
    const paths = ['startModel', 'startMcp', 'startRest'].map(key => translate(locale, key));
    assert.equal(new Set(paths).size, 3);
    assert.ok(paths.every(label => label?.trim()));
  }
});
