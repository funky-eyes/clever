import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { translate } from '../src/i18n.ts';

const page = readFileSync(new URL('../src/pages/LlmChatPolicy.tsx', import.meta.url), 'utf8');
const kinds = ['email', 'china_mobile', 'china_id_card', 'bank_card', 'us_ssn', 'ip_address', 'api_key', 'jwt', 'private_key'];
const base = { direction: 'both', action: 'redact', input_messages: 'latest_turn' };

test('the operator can select local detectors and the first capture separately in either console language', async () => {
  assert.ok(page.includes("name={[name, 'pii']}"));
  assert.match(page, /name=\{\[name, 'firstCapture'\]\}/);
  const { detectors } = await import('../src/llm-local-guardrails.ts');
  assert.deepEqual(Object.keys(detectors).sort(), [...kinds].sort());
  for (const key of ['llmGuardrailPii', 'llmGuardrailFirstCapture', 'llmGuardrailPiiHelp',
    'llmGuardrailCaptureHelp', ...Object.values(detectors)]) {
    for (const language of ['en-US', 'zh-CN']) {
      const label = translate(language, key);
      assert.ok(label && label !== key);
    }
  }
});

test('read, edit and save only the configured matcher, dropping hidden fields on type changes', async () => {
  assert.ok(page.includes('.map(localRulePayload)'));
  const { localRuleFields, localRulePayload, validLocalRule } = await import('../src/llm-local-guardrails.ts');
  for (const fields of [...kinds.map(pii => ({ pii })), { literal: 'a' }, { literal: 'a', join_messages: true, case_sensitive: false },
    { regex: '(a)' }, { regex: '(a)', capture_group: 1 }]) {
    const rule = { ...base, ...fields };
    assert.ok(validLocalRule(rule), JSON.stringify(fields));
    assert.deepEqual(localRulePayload(localRuleFields(rule)), rule);
  }
  const edited = { ...base, pattern: '(a)', pii: 'email', firstCapture: true, join_messages: true, case_sensitive: false };
  assert.deepEqual(localRulePayload({ ...edited, matcher: 'pii' }), { ...base, pii: 'email' });
  assert.deepEqual(localRulePayload({ ...edited, matcher: 'regex' }), { ...base, regex: '(a)', capture_group: 1 });
  assert.deepEqual(localRulePayload({ ...edited, matcher: 'literal', direction: 'output' }),
    { ...base, direction: 'output', literal: '(a)', case_sensitive: false });
  for (const fields of [{}, { pii: null }, { pii: false }, { pii: 'unknown' }, { pii: 'toString' }, { pii: 'email', regex: 'x' },
    { pii: 'email', join_messages: false }, { pii: 'email', capture_group: 1 }, { pii: 'email', case_sensitive: false },
    { literal: 'a', capture_group: 1 }, { literal: 'a', regex: '(a)' }, { literal: '' }, { literal: 'a'.repeat(257) },
    { regex: '(a)', capture_group: '1' }, { regex: 'x', capture_group: 0 }, { regex: 'a', join_messages: true }]) {
    assert.equal(validLocalRule({ ...base, ...fields }), false, JSON.stringify(fields));
  }
});
