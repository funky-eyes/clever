import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { validHashSources, validTargetRetries, hashSourcesForSave, routingControls, savedTargetRetries } from '../src/llm-routing-options.ts';

test('exponential retry timing is an explicit inference option', async () => {
  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes("name={['retry_policy', 'backoff']}"));
  assert.match(page, /showRoutingOptions && <Form.Item name=\{\['retry_policy', 'backoff'\]\}/);
  const { validBackoff } = await import('../src/llm-routing-options.ts');
  for (const choice of [undefined, 'fixed', 'exponential']) assert.equal(validBackoff(choice), true);
  for (const choice of [null, 0, false, [], 'linear', 'Exponential', 'exponential ']) assert.equal(validBackoff(choice), false);
});

test('configure passive cooldown independently of active probes and request retries', async () => {
  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes('name="custom_triggers"'), 'choose between default and explicit status codes');
  assert.match(page, /showRoutingOptions && <>\s*<Form.Item name="custom_triggers"/);
  assert.match(page, /showRoutingOptions \? cooldownForSave\(/);
  for (const field of ['trigger_statuses', 'trigger_on_transport', 'trigger_on_timeout', 'max_retry_after_ms']) {
    assert.ok(page.includes("name={['health_policy', '" + field + "']}"), field);
  }
  const { cooldownFields, cooldownForSave, validCooldown } = await import('../src/llm-routing-options.ts');
  const defaults = { trigger_on_timeout: true, trigger_on_transport: true, trigger_statuses: [], max_retry_after_ms: 0 };
  assert.deepEqual(cooldownFields(), defaults);
  assert.deepEqual(cooldownForSave(false, defaults), { ...defaults, trigger_statuses: null });
  assert.deepEqual(cooldownForSave(true, defaults), defaults);
  assert.deepEqual(cooldownForSave(true, {}), defaults);
  assert.equal(validCooldown({}), true);
  for (const statuses of [[], [401, 408, 409, 425, 429, 500, 599], Array.from({ length: 16 }, (_, i) => 501 + i)]) {
    const options = {
      trigger_statuses: statuses, trigger_on_timeout: false, trigger_on_transport: false, max_retry_after_ms: 600000,
    };
    assert.deepEqual(cooldownFields(options), options);
    assert.deepEqual(cooldownForSave(true, options), options);
    assert.deepEqual(cooldownForSave(false, options), { ...options, trigger_statuses: null });
    assert.equal(validCooldown(options), true);
  }
  for (const code of [null, {}, [null], ['500'], [429, 429], [200], [400], [403], [422], [499], [500.1], [600],
    Array.from({ length: 17 }, (_, i) => 500 + i)]) {
    assert.equal(validCooldown({ trigger_statuses: code }), false);
  }
  for (const field of ['trigger_on_timeout', 'trigger_on_transport']) {
    for (const bad of [null, 0, 1, 'true', []]) assert.equal(validCooldown({ [field]: bad }), false);
  }
  for (const ms of [0, 250, 600000]) assert.equal(validCooldown({ max_retry_after_ms: ms }), true);
  for (const ms of [-1, 1, 249, 249.9, 600001, null, '250']) assert.equal(validCooldown({ max_retry_after_ms: ms }), false);
});

test('retain hash order and remove stale header names on source type changes', () => {
  const sources = [{ type: 'header', name: 'X-Route' }, { type: 'cookie', name: 'sid' }, { type: 'api_key' }, { type: 'client_ip' }];
  assert.equal(validHashSources(sources), true);
  assert.deepEqual(hashSourcesForSave(sources), sources);
  assert.deepEqual(hashSourcesForSave([{ type: 'api_key', name: 'stale' }]), [{ type: 'api_key' }]);
  assert.equal(hashSourcesForSave([]), null);
  assert.equal(validHashSources(undefined), true);
  for (const bad of [null, {}, [null], ['cookie'], [{ type: 'user' }], [{ type: 'cookie' }],
    [{ type: 'header', name: ' ' }], [{ type: 'api_key', name: 'x' }],
    [sources[0], { type: 'header', name: 'x-route' }], Array(9).fill(sources[1])])
    assert.equal(validHashSources(bad), false);
});
test('zero disables inherited retries and limits stop at five', () => {
  for (const v of [0, 1, 5, undefined]) assert.equal(validTargetRetries(v), true);
  for (const v of [-1, 6, 0.5, null, '1']) assert.equal(validTargetRetries(v), false);
});

test('reserve credential, raw cookie and forwarding headers but allow exact named cookies', () => {
  for (const name of ['Authorization', 'PROXY-AUTHORIZATION', 'X-API-Key', 'api-key', 'Cookie', 'set-cookie',
    'X-Vault-Tokens', 'X-Forwarded-For', 'Forwarded']) {
    assert.equal(validHashSources([{ type: 'header', name }]), false);
  }
  assert.equal(validHashSources([{ type: 'header', name: 'X-AISIX-Routing-Key' }, { type: 'api_key' }]), true);
  assert.equal(validHashSources([{ type: 'cookie', name: 'sid' }]), true);
});

test('cyclic fallback is explicit and gets cleared on strategy changes', async () => {
  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes('name="fallback_order"'), 'the routing form needs to let the operator select fallback order');
  assert.match(page, /fallback_order:.*fallbackOrderForSave/);
  const { fallbackOrderForSave } = await import('../src/llm-routing-options.ts');
  assert.equal(fallbackOrderForSave('round_robin', 'cyclic'), 'cyclic');
  assert.equal(fallbackOrderForSave('round_robin'), 'registered');
  assert.equal(fallbackOrderForSave('round_robin', 'registered'), 'registered');
  for (const strategy of ['failover', 'consistent_hash', 'least_cost', 'least_latency', 'least_busy']) {
    assert.equal(fallbackOrderForSave(strategy, 'cyclic'), null);
  }
});

test('only concrete team Chat primaries can opt into public probes', async () => {
  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes('name="background_enabled"'), 'the operator must explicitly enable active health checks');
  assert.match(page, /background_check:.*probeForSave/);
  const { canProbe, validProbe, probeForSave } = await import('../src/llm-routing-options.ts');
  const model = { name: 'chat', capability: 'chat', team_id: 'team', provider_model: 'gpt' };
  assert.equal(canProbe(model, 'openai'), true);
  assert.equal(canProbe(model, 'azure-openai'), false);
  assert.equal(canProbe(model, undefined), false);
  for (const patch of [{ capability: 'embeddings' }, { team_id: null }, { catalog_model_id: 'shared' },
    { name: 'test-*' }, { provider_model: 'gpt-*' }]) {
    assert.equal(canProbe({ ...model, ...patch }, 'openai'), false);
  }
  const old = { interval_seconds: 5, timeout_seconds: 1 };
  const options = { ...old, prompt: 'ping', max_tokens: 32, ignore_statuses: [], stale_after_seconds: 1 };
  assert.equal(validProbe(undefined), true);
  assert.equal(validProbe(old), true);
  assert.equal(validProbe(options), true);
  assert.deepEqual(probeForSave(true, options), options);
  assert.deepEqual(probeForSave(true, old), {
    ...old, prompt: 'Respond with OK.', max_tokens: 8, ignore_statuses: [408, 429], stale_after_seconds: null,
  });
  assert.equal(probeForSave(false, options), null);
  assert.equal(probeForSave(undefined, options), undefined);
  for (const patch of [{ interval_seconds: 4 }, { interval_seconds: 3601 }, { timeout_seconds: 6 }, { timeout_seconds: 0 },
    { timeout_seconds: '3' }, { prompt: 'private' }, { max_tokens: 33 }, { max_tokens: 1.5 }, { max_tokens: 0 },
    { ignore_statuses: null }, { ignore_statuses: [400, 400] }, { ignore_statuses: [299] }, { ignore_statuses: ['429'] },
    { ignore_statuses: Array.from({ length: 17 }, (_, i) => 400 + i) }, { ignore_statuses: [600] },
    { stale_after_seconds: 0 }, { stale_after_seconds: 10801 }, { unsupported: true }]) {
    assert.equal(validProbe({ ...old, ...patch }), false);
  }
  for (const bad of [null, [], {}, false]) assert.equal(validProbe(bad), false);
});

test('only changing the provider restores retries from the saved policy', () => {
  const saved = [{ provider_id: 'a', retries: 5 }, { provider_id: 'b', retries: 0 }];
  assert.equal(savedTargetRetries(saved, 'new'), null);
  assert.equal(savedTargetRetries([{ provider_id: 'c' }], 'c'), null);
  assert.equal(savedTargetRetries(saved, 'b'), 0);
  assert.equal(savedTargetRetries(saved, 'a'), 5);

  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.match(page, /savedTargets\.current = policy\.targets/);
  const selector = page.slice(page.indexOf("name={[name, 'provider_id']}"), page.indexOf("name={[name, 'provider_model']}"));
  assert.match(selector, /onChange=/);
  assert.ok(selector.includes("setFieldValue(['targets', name, 'retries'], savedTargetRetries(savedTargets.current, providerId))"));
  assert.match(page, /onClick=\{\(\) => move\(name, name - 1\)\}/);
});

test('show the last health observation with or without an HTTP response', async () => {
  const page = readFileSync(new URL('../src/pages/LlmFallbacks.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes("t('llmProbeLast')"), 'a routing reader should see the last probe time and status');
  const { validProbeObservation } = await import('../src/llm-routing-options.ts');
  const timestamp = 1700000000000;
  assert.equal(validProbeObservation({}), true);
  assert.equal(validProbeObservation({ last_check_at_ms: timestamp }), true);
  assert.equal(validProbeObservation({ last_check_at_ms: timestamp, last_check_status: 503 }), true);
  assert.equal(validProbeObservation({ last_check_status: 429 }), false);
  for (const last_check_at_ms of [null, '1', -1, 0.5, Number.MAX_SAFE_INTEGER]) {
    assert.equal(validProbeObservation({ last_check_at_ms }), false);
  }
  for (const last_check_status of [null, '429', 99, 429.5, 1000]) {
    assert.equal(validProbeObservation({ last_check_at_ms: timestamp, last_check_status }), false);
  }
});

test('hash sources and target retries require inference routing, independent of classifier timeouts', () => {
  for (const capability of ['chat', 'responses_auto', 'embeddings', 'transcription']) {
    assert.deepEqual(routingControls(capability), { showTimeouts: true, showRoutingOptions: true });
  }
  assert.deepEqual(routingControls('semantic_classifier'), { showTimeouts: true, showRoutingOptions: false });
  for (const capability of ['files', 'batch', 'fine_tuning', 'video', 'realtime', 'fun_asr', 'passthrough']) {
    assert.deepEqual(routingControls(capability), { showTimeouts: false, showRoutingOptions: false });
  }
});
