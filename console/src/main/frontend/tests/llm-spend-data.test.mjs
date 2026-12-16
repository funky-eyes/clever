import test from 'node:test';
import assert from 'node:assert/strict';
import { parseBudgetThresholds, readBudget, readBudgetAlerts, providerTagRows, readConditionalBudgets, readScopedBudget, resourceTagsFromRows, validConditionalBudgetMatch } from '../src/llm-spend-data.ts';
import { registryPage, registryPayload, supportsModelCapability } from '../src/llm-data.ts';

test('scoped budget settings retain exact monetary values and require the expected subject', () => {
  const value = {
    scope: 'caller', subject_id: 'c', currency: 'USD', estimated: '0.000000000001', held: '1',
    uncertain: '0', daily_limit: '10', version: 2, remaining: '8.999999999999', overrun: '0',
    period_start_ms: 0, resets_at_ms: 86400000, enforcement: 'warn', thresholds_pct: [80, 100],
  };
  const perMember = { ...value, scope: 'team_member', totals_scope: 'all_members', enforcement: 'block',
    remaining: null, overrun: null, thresholds_pct: [] };
  assert.equal(readScopedBudget(perMember, 'team_member', 'c').limit, '10');
  for (const invalid of [{ enforcement: 'warn' }, { thresholds_pct: [80] }, { remaining: '8' }, { totals_scope: 'team' }])
    assert.throws(() => readScopedBudget({ ...perMember, ...invalid }, 'team_member', 'c'));
  assert.equal(readScopedBudget(value, 'caller', 'c').estimated, '0.000000000001');
  assert.deepEqual(readBudget(value), { ...value, period: 'day', timezone: 'UTC', limit: '10' });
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

test('explicit budget windows retain authoritative boundaries and reject ambiguous limits', () => {
  const day = {
    currency: 'USD', estimated: '0', held: '0', uncertain: '0',
    daily_limit: '10', limit: '10', period: 'day', timezone: 'UTC', version: 2,
    remaining: '10', overrun: '0', period_start_ms: 0, resets_at_ms: 86400000,
  };
  const quarter = {
    ...day, daily_limit: null, limit: '0', period: 'quarter', timezone: 'America/New_York', remaining: '0',
    period_start_ms: Date.parse('2026-01-01T05:00:00Z'), resets_at_ms: Date.parse('2026-04-01T04:00:00Z'),
  };
  assert.deepEqual(readBudget(day), day);
  const localDay = {
    ...day, daily_limit: null, limit: '0', timezone: 'America/New_York', remaining: '0',
    period_start_ms: Date.parse('2028-03-12T05:00:00Z'), resets_at_ms: Date.parse('2028-03-13T04:00:00Z'),
  };
  assert.deepEqual(readBudget(localDay), localDay);
  assert.throws(() => readBudget({ ...localDay, timezone: 'UTC' }));
  assert.deepEqual(readBudget(quarter), quarter);
  for (const period of ['week', 'month']) {
    const budget = { ...quarter, period };
    assert.deepEqual(readBudget(budget), budget);
    assert.throws(() => readBudget({ ...budget, daily_limit: '1' }));
  }
  assert.equal(readBudget({ ...quarter, limit: null }).limit, null);
  for (const invalid of [
    { ...day, limit: '0', daily_limit: '0' }, { ...day, limit: '12' },
    { ...day, timezone: 'Asia/Shanghai' }, { ...day, timezone: undefined },
    { ...quarter, timezone: 'Europe / Paris' }, { ...quarter, daily_limit: '1' },
    { ...quarter, limit: undefined }, { ...quarter, period_start_ms: undefined },
    { ...quarter, resets_at_ms: quarter.period_start_ms },
  ]) {
    assert.throws(() => readBudget(invalid));
  }
  const scoped = { ...quarter, scope: 'provider', subject_id: 'p', enforcement: 'block', thresholds_pct: [] };
  assert.deepEqual(readScopedBudget(scoped, 'provider', 'p'), scoped);
  const warning = { ...scoped, limit: '25.50', enforcement: 'warn', thresholds_pct: [80] };
  assert.deepEqual(readScopedBudget(warning, 'provider', 'p'), warning);
  assert.throws(() => readScopedBudget({ ...scoped, enforcement: 'warn' }, 'provider', 'p'));
  assert.throws(() => readScopedBudget({ ...scoped, thresholds_pct: [80] }, 'provider', 'p'));
});

test('budget alerts distinguish delivery status from charging and retain retry time', () => {
  const alert = {
    id: 'alert', scope: 'provider', subject_id: 'p', currency: 'EUR', daily_limit: '10', charged: '8.25',
    threshold_pct: 80, period_start_ms: 0, resets_at_ms: 86400000,
    created_at_ms: 1000, status: 'pending', attempts: 1, next_attempt_at_ms: 3000,
  };
  const quarter = {
    ...alert, id: 'quarter', period: 'quarter', limit: '10', daily_limit: null,
    period_start_ms: Date.parse('2026-01-01T05:00:00Z'), resets_at_ms: Date.parse('2026-04-01T04:00:00Z'),
  };
  const week = { ...quarter, id: 'week', period: 'week' };
  const month = { ...quarter, id: 'month', period: 'month' };
  assert.deepEqual(readBudgetAlerts({ items: [alert, quarter, week, month] }), [
    { ...alert, period: 'day', limit: '10' }, quarter, week, month,
  ]);
  assert.throws(() => readBudgetAlerts({ items: [{ ...quarter, daily_limit: '10' }] }));
  assert.throws(() => readBudgetAlerts({ items: [{ ...quarter, limit: undefined }] }));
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

test('conditional budgets keep exact AND selector IDs and support a disabled or zero UTC limit', () => {
  const policy = {
    id: 'cbc007d4-efa4-4a25-9687-d2a01e132620', version: 0, match: { caller_id: 'Caller-a', model_id: 'Model-a' },
    currency: 'USD', period: 'day', timezone: 'UTC', limit: '0', estimated: '1', held: '0', uncertain: '0',
    remaining: '0', overrun: '1', period_start_ms: 0, resets_at_ms: 86400000,
  };
  assert.deepEqual(readConditionalBudgets({ items: [policy] }), [policy]);
  const tagged = { ...policy, match: { 'tag:region': 'cn', 'model_tag:region': 'CN' } };
  assert.deepEqual(readConditionalBudgets({ items: [tagged] }), [tagged]);
  assert.equal(validConditionalBudgetMatch({ 'tag:': 'cn' }), false);
  assert.equal(validConditionalBudgetMatch({ 'model_tag:region': 1 }), false);
  const disabled = { ...policy, limit: null, remaining: null, overrun: null };
  assert.deepEqual(readConditionalBudgets({ items: [disabled] }), [disabled]);
  assert.throws(() => readConditionalBudgets({ items: [policy, policy] }));
  for (const match of [{}, { caller_id: null }, { provider_id: 'a/b' }, { team_id: 'a' }, ['Caller-a']]) {
    assert.throws(() => readConditionalBudgets({ items: [{ ...policy, match }] }));
  }
});

test('provider tags preserve case-sensitive values and validate exact AND conditions', () => {
  const tags = resourceTagsFromRows([{ key: 'region', value: 'CN' }, { key: 'tier', value: '沙盒' }]);
  assert.deepEqual(tags, { region: 'CN', tier: '沙盒' });
  assert.throws(() => resourceTagsFromRows([{ key: 'region', value: 'CN' }, { key: 'region', value: 'cn' }]));
  assert.throws(() => resourceTagsFromRows([{ key: 'Region', value: 'CN' }]));
  assert.throws(() => resourceTagsFromRows([{ key: 'region', value: 'CN\u00a0' }]));

  const match = { provider_id: 'p1', 'provider_key_tag:region': 'CN', 'provider_key_tag:tier': '沙盒' };
  assert.ok(validConditionalBudgetMatch(match));
  assert.deepEqual(providerTagRows(match), [{ key: 'region', value: 'CN' }, { key: 'tier', value: '沙盒' }]);
  assert.ok(!validConditionalBudgetMatch({ 'provider_key_tag:Region': 'CN' }));
  assert.ok(!validConditionalBudgetMatch({ 'provider_key_tag:region': 1 }));

  const provider = {
    id: 'p1', team_id: 'team', name: 'provider', base_url: 'https://example.com/v1', enabled: true,
    has_secret: true, version: 1, adapter: 'openai', tags,
  };
  assert.deepEqual(registryPage('providers', 'team', { items: [provider] }).rows[0].tags, tags);
  assert.deepEqual(registryPayload('providers', { ...provider, tags: {} }, provider).tags, {});
});

test('conditional budget selectors distinguish member, account ID and credential tags', () => {
  const match = {
    member_id: 'human-id',
    provider_account_id: 'account-id',
    'provider_key_tag:region': 'CN',
    'provider_account_tag:region': 'cn',
  };
  assert.ok(validConditionalBudgetMatch(match));
  assert.ok(validConditionalBudgetMatch({ member_id: 'human-id' }));
  assert.ok(validConditionalBudgetMatch({ 'provider_account_tag:region': 'cn' }));
  assert.ok(validConditionalBudgetMatch({ provider_account_id: 'account-id' }));
  assert.equal(validConditionalBudgetMatch({ member_id: 'team/member' }), false);
  assert.equal(validConditionalBudgetMatch({ 'provider_account_tag:region': 1 }), false);
  assert.equal(validConditionalBudgetMatch({ 'provider_account_tag:REGION': 'cn' }), false);
  assert.deepEqual(providerTagRows(match), [{ key: 'region', value: 'CN' }]);
});
