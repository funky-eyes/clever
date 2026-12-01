import test from 'node:test';
import assert from 'node:assert/strict';
import { registryPage, registryPayload, llmPath, policyBody, readPolicy, readUsage, conditionalQuotaBody, readConditionalQuotas } from '../src/llm-data.ts';
import { wantsRawApiResponse } from '../src/raw-response.ts';

test('registry pages check team scope and retain only display metadata', () => {
  const p = {
    team_id: 'a',
    id: 'id',
    name: 'primary',
    enabled: true,
    has_secret: true,
    base_url: 'https://example.org/v1',
    version: 3,
    secret: 'internal',
  };
  assert.equal(llmPath('a/b'), '/teams/a%2Fb/llm/');
  assert.throws(() => registryPage('providers', 'b', { items: [p] }));
  const page = registryPage('providers', 'a', { items: [p], can_manage: true });
  assert.equal(page.canManage, true);
  assert.equal('secret' in page.rows[0], false);
  assert.equal(registryPage('providers', 'a', { items: [] }).canManage, false);
  assert.throws(() => registryPage('providers', 'a', { items: [{ ...p, version: 2 ** 54 }] }));
  const fields = { name: 'primary', enabled: true, base_url: p.base_url, secret: 'typed' };
  assert.equal('secret' in registryPayload('providers', fields, p), false);
  assert.equal(registryPayload('providers', { ...fields, secretMode: 'replace' }, p).secret, 'typed');
  assert.equal(registryPayload('providers', { ...fields, secretMode: 'clear' }, p).secret, null);
  assert.equal(registryPayload('providers', fields, p).version, 3);
});

test('quota replacement preserves full database integers and clears empty limits', () => {
  const path = '/teams/a/llm/quotas/models/m';
  assert.ok(wantsRawApiResponse(path, 'GET'));
  assert.ok(wantsRawApiResponse('/llm/quotas/models/m', 'GET'));
  assert.ok(!wantsRawApiResponse(path, 'PUT'));
  const raw = '{"version":9007199254740993,"rpm":null,"concurrency":1,"tpm":9223372036854775807,"daily_tokens":null}';
  const policy = readPolicy(raw);
  assert.equal(policy.tpm, '9223372036854775807');
  assert.equal(policyBody(policy.version, policy), raw);
  for (const v of ['0', '-1', '1.5', '1e3', '9223372036854775808', '1,"rpm":1'])
    assert.throws(() => policyBody('0', { rpm: v }));
});

test('usage preserves unknown, zero and precise totals', () => {
  assert.ok(wantsRawApiResponse('/teams/a/llm/usage?caller_id=c', 'GET'));
  assert.ok(wantsRawApiResponse('/llm/usage', 'GET'));
  assert.ok(wantsRawApiResponse('/llm/usage?caller_id=c', 'GET'));
  const raw =
    '{"requests":1,"attempts":1,"first_content_events":1,"usage_states":{"pending":0,"provider_reported":1,"unavailable":0,"incomplete":0},"outcomes":{"success":1,"client_closed":0,"timeout":0,"upstream_error":0,"shutdown":0},"tokens":{"input":0,"output":92233720368547758070,"cached":null,"total":92233720368547758070}}';
  const v = readUsage(raw);
  assert.equal(v.input, '0');
  assert.equal(v.cached, null);
  assert.equal(v.total, '92233720368547758070');
  assert.throws(() => readUsage('{}'));
});

test('usage reads estimated subtotals separately and still accepts older reports', () => {
  const base = {
    requests: 2, attempts: 3, first_content_events: 2,
    usage_states: { pending: 0, provider_reported: 1, unavailable: 0, incomplete: 1 },
    outcomes: { success: 2, client_closed: 1, timeout: 0, upstream_error: 0, shutdown: 0 },
    tokens: { input: 10, output: 5, cached: null, total: 15 },
  };
  const old = readUsage(JSON.stringify(base));
  assert.equal(old.estimated, undefined);
  assert.equal(old.estimated_attempts, undefined);
  const estimate = readUsage(JSON.stringify({
    ...base,
    usage_states: { ...base.usage_states, estimated: 1 },
    estimated_tokens: { attempts: 2, input: 7, output: 4, total: 11 },
  }));
  assert.equal(estimate.attempts, '3');
  assert.equal(estimate.total, '15');
  assert.equal(estimate.estimated, '1');
  assert.equal(estimate.estimated_attempts, '2');
  assert.equal(estimate.estimated_total, '11');
  assert.throws(() => readUsage(JSON.stringify({ ...base, estimated_tokens: { attempts: 2, total: 'unknown' } })));
});

test('conditional quota policy reads and sends exact 64-bit limits and versions', () => {
  const raw = '{"items":[{"id":"p","name":"Scheduled","enabled":true,"match":{"model_id":"m"},'
    + '"group_by":"caller","window":"second","max_requests":9223372036854775807,"version":9007199254740993,'
    + '"schedules":[{"timezone":"UTC","days_of_week":["mon"],"start_time":"09:00","end_time":"24:00"}]}]}';
  assert.ok(wantsRawApiResponse('/teams/a/llm/quota-policies', 'GET'));
  assert.ok(wantsRawApiResponse('/llm/quota-policies', 'GET'));
  assert.ok(!wantsRawApiResponse('/teams/a/llm/quota-policies/p', 'PUT'));
  const [row] = readConditionalQuotas(raw);
  assert.equal(row.max_requests, '9223372036854775807');
  assert.equal(row.version, '9007199254740993');
  const outbound = conditionalQuotaBody(row, row.version);
  assert.match(outbound, /"max_requests":9223372036854775807,"version":9007199254740993/);
  assert.deepEqual(JSON.parse(outbound).schedules, row.schedules);
  assert.throws(() => conditionalQuotaBody({ ...row, max_requests: '9223372036854775808' }));
  assert.throws(() => conditionalQuotaBody({ ...row, schedules: [{ ...row.schedules[0], dates: ['2026-12-01'] }] }));
  assert.throws(() => readConditionalQuotas(raw.replace('"mon"', '1')));
});
