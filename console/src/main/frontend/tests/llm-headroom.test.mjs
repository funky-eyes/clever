import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { translate } from '../src/i18n.ts';

const page = readFileSync(new URL('../src/pages/LlmChatPolicy.tsx', import.meta.url), 'utf8');
const registry = readFileSync(new URL('../src/pages/LlmPage.tsx', import.meta.url), 'utf8');

test('the model editor exposes optional combined usage and explains per-call metering in both locales', () => {
  assert.ok(page.includes("name={['headroom', 'aggregate_usage']}"));
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmHeadroomAggregateUsage'), /CCR/);
    assert.match(translate(locale, 'llmHeadroomAggregateHelp'), /meter|计量/);
  }
});

test('stored Responses has a dedicated compression-only editor with no retrieval switch', () => {
  assert.ok(registry.includes("statefulResponses={chatPolicy.capability === 'responses_state'}"));
  assert.ok(page.includes('statefulResponses') && page.includes('llmHeadroomStateful'));
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmHeadroomStateful'), /CCR/);
  }
});

test('bridge relay and turn-local affinity are separately explained opt-ins in both locales', () => {
  assert.ok(page.includes("name={['headroom', 'bridge_retrieval']}"));
  assert.ok(page.includes("name={['headroom', 'affinity_header']}"));
  assert.ok(registry.includes('bridgeResponses='));
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmHeadroomBridge'), /Responses/);
    assert.match(translate(locale, 'llmHeadroomBridgeHelp'), /Chat/);
    assert.match(translate(locale, 'llmHeadroomAffinityHelp'), /X-Clever-Headroom-Affinity/);
  }
});

const base = { api_base: 'https://headroom.example', timeout_ms: 9000, fail_open: true };
const toggles = { aggregate_usage: true, bridge_retrieval: true, affinity_header: true };
test('only applicable CCR switches are submitted and the write payload never includes view-only fields', async () => {
  assert.ok(page.includes('headroomPayload('));
  const { headroomPayload, headroomFields } = await import('../src/llm-headroom.ts');
  const policy = { ...base, ccr_retrieval: true, ...toggles, has_credential: true, credential: 'do-not-echo' };
  assert.deepEqual(headroomFields(policy), { ...base, ccr_retrieval: true, ...toggles });
  assert.deepEqual(headroomPayload(policy, false, true), { ...base, ccr_retrieval: true, ...toggles });
  assert.deepEqual(headroomPayload(policy, false, false), { ...base, ccr_retrieval: true, aggregate_usage: true, affinity_header: true });
  assert.deepEqual(headroomPayload(policy, true, true), { ...base, ccr_retrieval: false });
  assert.deepEqual(headroomPayload({ ...policy, ccr_retrieval: false }, false, true), { ...base, ccr_retrieval: false });
  assert.deepEqual(headroomPayload(headroomFields(base), false, false), { ...base, ccr_retrieval: false });
  assert.deepEqual(headroomFields(null), { api_base: '', timeout_ms: 60000, fail_open: false, ccr_retrieval: false,
    aggregate_usage: false, bridge_retrieval: false, affinity_header: false });
});

test('the policy reader accepts old configurations and rejects malformed switches', async () => {
  assert.ok(page.includes('validHeadroom('));
  const { validHeadroom } = await import('../src/llm-headroom.ts');
  const policy = { ...base, has_credential: true };
  assert.ok(validHeadroom(policy));
  assert.ok(validHeadroom({ ...policy, ...toggles, ccr_retrieval: true }));
  for (const key of ['ccr_retrieval', ...Object.keys(toggles)]) {
    for (const value of ['false', null, 0, {}]) assert.equal(validHeadroom({ ...policy, [key]: value }), false);
  }
  for (const value of [null, 42, base, { ...policy, api_base: '' }, { ...policy, api_base: 'a'.repeat(2049) },
    { ...policy, timeout_ms: 0 }, { ...policy, timeout_ms: 60001 }, { ...policy, timeout_ms: 2.5 },
    { ...policy, fail_open: null }]) assert.equal(validHeadroom(value), false);
});

test('UTF-8 byte limits persist on both reversible and compression-only policies', async () => {
  assert.ok(page.includes("name={['headroom', 'turn_id_utf8']}"));
  const { validHeadroom, headroomFields, headroomPayload } = await import('../src/llm-headroom.ts');
  const stored = { ...base, has_credential: true, turn_id_utf8: true };
  assert.ok(validHeadroom(stored));
  const fields = headroomFields(stored);
  assert.equal(fields.turn_id_utf8, true);
  for (const stateful of [true, false]) {
    const body = headroomPayload(fields, stateful, false);
    assert.deepEqual(body, { ...base, ccr_retrieval: false, turn_id_utf8: true });
    assert.ok(!Object.hasOwn(headroomPayload({ ...fields, turn_id_utf8: false }, stateful, false), 'turn_id_utf8'));
  }
  for (const bad of ['on', null, 0, []]) assert.equal(validHeadroom({ ...stored, turn_id_utf8: bad }), false);
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmHeadroomUtf8'), /UTF-8/);
    assert.match(translate(locale, 'llmHeadroomUtf8Help'), /128/);
  }
});

test('local usage estimation needs both a reversible turn and aggregate visibility', async () => {
  assert.ok(page.includes("name={['headroom', 'estimate_missing_usage']}"));
  const { validHeadroom, headroomFields, headroomPayload } = await import('../src/llm-headroom.ts');
  const stored = { ...base, has_credential: true, ccr_retrieval: true, aggregate_usage: true, estimate_missing_usage: true };
  const fields = headroomFields(stored);
  assert.equal(fields.estimate_missing_usage, true);
  assert.deepEqual(headroomPayload(fields, false, false), { ...base, ccr_retrieval: true, aggregate_usage: true, estimate_missing_usage: true });
  for (const hidden of [{ aggregate_usage: false }, { ccr_retrieval: false }, { estimate_missing_usage: false }]) {
    assert.equal(headroomPayload({ ...fields, ...hidden }, false, false).estimate_missing_usage, undefined);
  }
  assert.equal(headroomPayload(fields, true, false).estimate_missing_usage, undefined);
  assert.ok(validHeadroom(stored));
  for (const invalid of [{ aggregate_usage: false }, { ccr_retrieval: false }, { estimate_missing_usage: null },
    { estimate_missing_usage: 'true' }]) assert.equal(validHeadroom({ ...stored, ...invalid }), false);
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmHeadroomEstimateHelp'), /X-Clever-Usage-Estimated/);
    assert.match(translate(locale, 'llmHeadroomEstimate'), /Estimate|估算/);
  }
});

test('retrieval cache is opt-in and requires an active aggregate policy and eligible Chat cache', async () => {
  const { validHeadroom, headroomFields, headroomPayload } = await import('../src/llm-headroom.ts');
  const active = { ...base, has_credential: true, ccr_retrieval: true, aggregate_usage: true, cache_retrieval: true };
  assert.equal(validHeadroom(active), true);
  assert.equal(headroomFields(active).cache_retrieval, true);
  assert.equal(headroomPayload(active, false, false, true).cache_retrieval, true);
  for (const flags of [{ ccr_retrieval: false }, { aggregate_usage: false }, { cache_retrieval: 'true' }]) {
    assert.equal(validHeadroom({ ...active, ...flags }), false);
  }
  for (const flags of [{ ccr_retrieval: false }, { aggregate_usage: false }, { cache_retrieval: false }]) {
    assert.equal(headroomPayload({ ...active, ...flags }, false, false, true).cache_retrieval, undefined);
  }
  assert.equal(headroomPayload(active, true, false, true).cache_retrieval, undefined);
  assert.equal(headroomPayload(active, false, false, false).cache_retrieval, undefined);
  assert.ok(page.includes("name={['headroom', 'cache_retrieval']}"));
  for (const locale of ['en-US', 'zh-CN']) assert.match(translate(locale, 'llmHeadroomCache'), /CCR/);
});
