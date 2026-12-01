import test from 'node:test';
import assert from 'node:assert/strict';
import { parseBudgetThresholds, readBudgetAlerts, readScopedBudget } from '../src/llm-spend-data.ts';
import { registryPage, supportsModelCapability } from '../src/llm-data.ts';

test('scoped budget settings retain exact monetary values and require the expected subject', () => {
  const value = {
    scope: 'caller', subject_id: 'c', currency: 'USD', estimated: '0.000000000001', held: '1',
    uncertain: '0', daily_limit: '10', version: 2, remaining: '8.999999999999', overrun: '0',
    period_start_ms: 0, resets_at_ms: 86400000, enforcement: 'warn', thresholds_pct: [80, 100],
  };
  assert.equal(readScopedBudget(value, 'caller', 'c').estimated, '0.000000000001');
  assert.throws(() => readScopedBudget(value, 'provider', 'c'));
  assert.throws(() => readScopedBudget(value, 'caller', 'other'));
  assert.throws(() => readScopedBudget({ ...value, daily_limit: null }, 'caller', 'c'));
  assert.throws(() => readScopedBudget({ ...value, thresholds_pct: [100, 80] }, 'caller', 'c'));
  assert.deepEqual(parseBudgetThresholds(' 100, 80 '), [80, 100]);
  assert.deepEqual(parseBudgetThresholds(''), []);
  for (const invalid of ['80,80', '0', '201', '1e2', '80,', '17.5']) {
    assert.throws(() => parseBudgetThresholds(invalid));
  }
});

test('budget alerts distinguish delivery status from charging and retain retry time', () => {
  const alert = {
    id: 'alert', scope: 'provider', subject_id: 'p', currency: 'EUR', daily_limit: '10', charged: '8.25',
    threshold_pct: 80, period_start_ms: 0, resets_at_ms: 86400000,
    created_at_ms: 1000, status: 'pending', attempts: 1, next_attempt_at_ms: 3000,
  };
  assert.deepEqual(readBudgetAlerts({ items: [alert] }), [alert]);
  assert.throws(() => readBudgetAlerts({ items: [{ ...alert, status: 'sent' }] }));
  assert.throws(() => readBudgetAlerts({ items: [{ ...alert, attempts: -1 }] }));
  assert.throws(() => readBudgetAlerts({ items: [{ ...alert, charged: 8.25 }] }));
});

test('registry accepts explicitly audio-output-capable OpenAI-shaped models', () => {
  const model = {
    id: 'm', team_id: 'team', name: 'audio', provider_id: 'p', provider_model: 'audio-model',
    capability: 'chat_audio_output', enabled: true, version: 0,
  };
  assert.equal(registryPage('models', 'team', { items: [model] }).rows[0].capability, 'chat_audio_output');
  assert.ok(supportsModelCapability('openai', 'chat_audio_output'));
  assert.ok(supportsModelCapability('azure-openai', 'chat_audio_output'));
  assert.ok(!supportsModelCapability('anthropic', 'chat_audio_output'));
});
