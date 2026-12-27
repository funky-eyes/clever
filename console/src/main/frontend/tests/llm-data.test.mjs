import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { registryPage, registryPayload, providerAdapters, supportsModelCapability, llmPath, policyBody, readPolicy, readUsage, conditionalQuotaBody, readConditionalQuotas } from '../src/llm-data.ts';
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

test('native cloud providers restrict aliases to supported model capabilities', () => {
  const supported = [
    'chat', 'gemini_generate', 'video', 'realtime', 'passthrough', 'chat_audio_input', 'chat_audio_output', 'embeddings', 'responses',
    'responses_bridge', 'responses_auto', 'responses_state', 'rerank', 'speech', 'image_generation',
    'image_editing', 'transcription', 'translation', 'completions', 'files', 'batch', 'fine_tuning', 'decisions',
  ];
  for (const capability of ['files', 'batch', 'fine_tuning']) assert.ok(supportsModelCapability('openai', capability));
  assert.ok(supportsModelCapability('openai', 'decisions'));
  for (const adapter of ['typesafe', 'openrouter']) {
    assert.ok(providerAdapters.includes(adapter));
    assert.deepEqual(supported.filter(capability => supportsModelCapability(adapter, capability)), ['decisions']);
    assert.equal(supportsModelCapability(adapter, 'semantic_classifier'), adapter === 'typesafe');
    const row = { id: adapter, team_id: null, name: adapter, adapter, base_url: 'https://provider.example', enabled: true, has_secret: true, version: 0 };
    assert.deepEqual(registryPage('providers', null, { items: [row] }).rows, [row]);
  }
  assert.ok(supportsModelCapability('openai', 'gemini_generate'));
  assert.equal(supportsModelCapability('openai', 'video'), false);
  for (const capability of ['realtime', 'passthrough']) assert.ok(supportsModelCapability('openai', capability));
  for (const adapter of ['zhipuai', 'runwayml', 'alibaba', 'volcengine']) {
    assert.ok(providerAdapters.includes(adapter));
    assert.deepEqual(supported.filter(capability => supportsModelCapability(adapter, capability)), ['video']);
  }
  for (const adapter of ['cohere', 'jina']) {
    assert.ok(providerAdapters.includes(adapter));
    assert.deepEqual(supported.filter(capability => supportsModelCapability(adapter, capability)), ['rerank']);
    const row = { id: adapter, team_id: null, name: adapter, adapter, base_url: 'https://provider.example', enabled: true, has_secret: true, version: 0 };
    assert.deepEqual(registryPage('providers', null, { items: [row] }).rows, [row]);
  }
  for (const adapter of ['bedrock', 'vertex']) {
    assert.ok(providerAdapters.includes(adapter));
    assert.deepEqual(supported.filter(capability => supportsModelCapability(adapter, capability)),
      adapter === 'vertex' ? ['chat', 'gemini_generate', 'embeddings', 'responses_bridge', 'responses_auto'] : ['chat', 'embeddings', 'responses_bridge', 'responses_auto', 'rerank']);
  }
  assert.deepEqual(supported.filter(capability => supportsModelCapability('anthropic', capability)), ['chat', 'responses_bridge', 'responses_auto']);
  assert.deepEqual(supported.filter(capability => supportsModelCapability('azure-openai', capability)),
    ['chat', 'realtime', 'chat_audio_input', 'chat_audio_output', 'embeddings', 'responses', 'responses_bridge', 'responses_auto', 'speech',
      'image_generation', 'image_editing', 'transcription', 'translation', 'files', 'batch', 'fine_tuning', 'decisions']);
  assert.ok(providerAdapters.includes('azure-cohere'));
  assert.deepEqual(supported.filter(capability => supportsModelCapability('azure-cohere', capability)),
    ['embeddings', 'rerank']);
});

test('native cloud credentials are write-only and replaced or cleared explicitly', () => {
  for (const [adapter, secret] of [
    ['bedrock', '{"access_key_id":"fixture","secret_access_key":"test","region":"us-east-1"}'],
    ['vertex', '{"client_email":"service@example.test","private_key":"line\\nline"}'],
  ]) {
    const row = {
      id: adapter, team_id: null, name: adapter, adapter, base_url: 'https://example.test', enabled: true,
      version: 1, has_secret: true,
    };
    const provider = registryPage('providers', null, { items: [{ ...row, secret }] }).rows[0];
    assert.deepEqual(provider, row);
    const fields = { ...row, secret };
    const keep = registryPayload('providers', { ...fields, secretMode: 'keep' }, provider);
    assert.deepEqual(keep, {
      name: row.name, enabled: true, adapter, base_url: row.base_url, version: 1,
    });
    assert.deepEqual(registryPayload('providers', { ...fields, secretMode: 'replace' }, provider), { ...keep, secret });
    assert.deepEqual(registryPayload('providers', { ...fields, secretMode: 'clear' }, provider), { ...keep, secret: null });
    assert.throws(() => registryPage('providers', null, { items: [{ ...row, adapter: `${adapter}-unknown` }] }));
  }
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
  assert.deepEqual(row.group_by, ['caller']);
  assert.equal(JSON.parse(outbound).group_by, 'caller');
  assert.match(outbound, /"max_requests":9223372036854775807,"version":9007199254740993/);
  assert.deepEqual(JSON.parse(outbound).schedules, row.schedules);
  assert.throws(() => conditionalQuotaBody({ ...row, max_requests: '9223372036854775808' }));
  assert.throws(() => conditionalQuotaBody({ ...row, schedules: [{ ...row.schedules[0], dates: ['2026-12-01'] }] }));
  assert.throws(() => readConditionalQuotas(raw.replace('"mon"', '1')));
});

test('combined quotas preserve each exact number and reject mixed shapes', () => {
  const payload = '{"items":[{"id":"p","name":"policy","enabled":true,"version":9223372036854775807,"match":{},'
    + '"group_by":"team","schedules":[],"limits":{"rps":0,"rpm":9007199254740993,"rph":3,"rpd":4,"tpm":5,'
    + '"tpd":9223372036854775807,"concurrency":4294967295,"window_type":"sliding"}}]}';
  const [row] = readConditionalQuotas(payload);
  assert.equal(row.limits.rpm, '9007199254740993');
  assert.equal(row.limits.tpd, '9223372036854775807');
  assert.equal(row.limits.rps, '0');
  const saved = conditionalQuotaBody(row, row.version);
  assert.match(saved, /"version":9223372036854775807/);
  assert.match(saved, /"rpm":9007199254740993/);
  assert.match(saved, /"tpd":9223372036854775807/);
  assert.deepEqual(JSON.parse(saved).limits, JSON.parse(payload).items[0].limits);
  assert.ok(!saved.includes('"window"') && !saved.includes('"max_requests"'));
  for (const value of ['"1"', 'null', 'true', '0.5', '-1', '9223372036854775808']) {
    assert.throws(() => readConditionalQuotas(payload.replace('"rpm":9007199254740993', '"rpm":' + value)));
  }
  const simple = { ...row, limits: { tpm: '3', rps: '' } };
  assert.deepEqual(JSON.parse(conditionalQuotaBody(simple)).limits,{tpm:3});
  assert.deepEqual(JSON.parse(conditionalQuotaBody({ ...simple, action: 'reject' })).limits, { tpm: 3 });
  for (const limits of [null, [], {}, { rpm: '1.2' }, { concurrency: '4294967296' }, { rps: '-1' },
    { window_type: 'fixed' }, { tps: '1' }, { rph: '9223372036854775808' }, { rpm: '1', window_type: 'rolling' }]) {
    assert.throws(() => conditionalQuotaBody({ ...row, limits }));
    assert.throws(() => readConditionalQuotas(JSON.stringify({items:[{...row,limits}]})));
  }
  for (const extra of [{ window: 'hour' }, {max_requests:'10'}, {window_type:'fixed'}, {action:'queue'}]) {
    assert.throws(() => readConditionalQuotas(JSON.stringify({items:[{...row,...extra}]})));
    assert.throws(() => conditionalQuotaBody({ ...row, ...extra }));
  }
  const page = readFileSync(new URL('../src/pages/LlmConditionalQuotas.tsx', import.meta.url), 'utf8');
  assert.match(page, /llmQuotaCombined/);
  assert.match(page, /llmQuotaRps/);
});

test('request accounting applies only to non-target request dimensions and preserves exact values', () => {
  const raw = '{"items":[{"id":"x","version":0,"name":"policy","enabled":true,"group_by":["caller_tag:region","model"],"match":{},'
    + '"schedules":[],"conditions":[{"dimension":"tag:region","operator":"==","value":"east"}],'
    + '"limits":{"rpd":9007199254740993,"request_accounting":"request","tpm":2,"token_accounting":"completion"}}]}';
  const [row] = readConditionalQuotas(raw);
  assert.equal(row.limits.request_accounting, 'request');
  assert.equal(row.limits.rpd, '9007199254740993');
  const sent = conditionalQuotaBody(row);
  assert.match(sent, /"rpd":9007199254740993\b/);
  assert.match(sent, /"request_accounting":"request"/);
  assert.match(sent, /"token_accounting":"completion"/);
  for (const key of ['rps', 'rpm', 'rph', 'rpd']) {
    const incremental = { ...row, limits: { [key]: '0', request_accounting: 'attempt' } };
    assert.equal(conditionalQuotaBody(incremental).includes('request_accounting'), false);
    assert.equal(JSON.parse(conditionalQuotaBody({ ...row, limits: { [key]: '0', request_accounting: 'request' } })).limits[key], 0);
  }
  for (const mode of [false, null, [], {}, 1, 'Request', 'request ', 'aggregate']) {
    assert.throws(() => readConditionalQuotas(raw.replace('"request"', JSON.stringify(mode))));
    assert.throws(() => conditionalQuotaBody({ ...row, limits: { rpm: '3', request_accounting: mode } }));
  }
  for (const only of ['tpm', 'tpd', 'concurrency']) {
    assert.throws(() => conditionalQuotaBody({ ...row, limits: { [only]: '1', request_accounting: 'request' } }));
  }
  for (const invalid of [
    { match: { provider_id: 'target' } },
    ...['tag:region', 'provider', 'provider_key'].map((value) => ({ group_by: [value] })),
    ...['provider', 'model_tag:region', 'provider_key_tag:region'].map((dimension) => ({
      conditions: [{ logic: 'or', children: [...row.conditions, { dimension, operator: '==', value: 'target', negate: true }] }],
    })),
  ]) {
    assert.throws(() => conditionalQuotaBody({ ...row, ...invalid }));
    assert.doesNotThrow(() => conditionalQuotaBody({ ...row, ...invalid, limits: { rpm: '3' } }));
  }
  assert.throws(() => readConditionalQuotas(raw.replace('caller_tag:region', 'provider')));
  const page = readFileSync(new URL('../src/pages/LlmConditionalQuotas.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes("name={['limits', 'request_accounting']}"));
});

test('CCR turns can group a model-tagged alias without accepting provider or account filters', () => {
  const policy = { name: 'turn', group_by: 'model', enabled: true, match: {}, schedules: [],
    conditions: [{ logic: 'or', negate: true, children: [
      { dimension: 'model_tag:tier', operator: '~=', value: 'gold' }
    ] }], limits: { rpd: 1, request_accounting: 'ccr_turn' } };
  const raw = JSON.stringify({ items: [{ id: 'p', version: 1, ...policy }] });
  const [row] = readConditionalQuotas(raw);
  assert.equal(row.limits.request_accounting, 'ccr_turn');
  assert.equal(JSON.parse(conditionalQuotaBody(row)).limits.request_accounting, 'ccr_turn');
  for (const key of ['provider', 'provider_key', 'tag:tier'])
    assert.throws(() => conditionalQuotaBody({ ...row, group_by: key }));
  for (const key of ['provider', 'provider_key_tag:tier'])
    assert.throws(() => readConditionalQuotas(raw.replace('model_tag:tier', key)));
  assert.throws(() => conditionalQuotaBody({ ...row, match: { provider_id: 'p' } }));
  assert.throws(() => conditionalQuotaBody({ ...row, limits: { tpd: '10', request_accounting: 'ccr_turn' } }));
  assert.throws(() => readConditionalQuotas(raw.replace('ccr_turn', 'request')));
});

test('completion token charging is explicit and valid only for token limits', () => {
  const raw = '{"items":[{"id":"p","name":"after","version":2,"enabled":true,"match":{},"group_by":"team",'
    + '"schedules":[],"limits":{"tpm":1,"token_accounting":"completion"}}]}';
  const [row] = readConditionalQuotas(raw);
  assert.equal(row.limits.token_accounting, 'completion');
  assert.deepEqual(JSON.parse(conditionalQuotaBody(row)).limits, { tpm: 1, token_accounting: 'completion' });
  const pre = { ...row, limits: { tpd: '3', token_accounting: 'admission' } };
  assert.deepEqual(JSON.parse(conditionalQuotaBody(pre)).limits, { tpd: 3 });
  for (const mode of [false, null, 42, 'unknown', '', 'Completion']) {
    assert.throws(() => readConditionalQuotas(raw.replace('"completion"', JSON.stringify(mode))));
    assert.throws(() => conditionalQuotaBody({ ...row, limits: { tpm: '3', token_accounting: mode } }));
  }
  assert.throws(() => readConditionalQuotas(raw.replace('tpm','rpm')));
  assert.throws(() => conditionalQuotaBody({ ...row, limits: { rpm: '3', token_accounting: 'completion' } }));
  const page = readFileSync(new URL('../src/pages/LlmConditionalQuotas.tsx', import.meta.url), 'utf8');
  assert.match(page, /llmQuotaTokenAccounting/);
});

test('editing preserves nested quota conditions, window type and caller tag groups', () => {
  const conditions = [{ logic: 'or', negate: true, children: [
    { dimension: 'member', operator: 'in', value: ['m1', 'm2'] },
    { dimension: 'model_name', operator: '~*', value: '^chat' },
  ] }];
  const current = { id: 'p', version: 3, enabled: true, name: 'window', match: {}, schedules: [],
    window: 'hour', window_type: 'sliding', max_requests: 3, group_by: 'caller_tag:region', conditions };
  const read = (change) => readConditionalQuotas(JSON.stringify({ items: [{ ...current, ...change }] }))[0];
  const row = read({});
  assert.deepEqual(row.group_by, ['caller_tag:region']);
  const saved = JSON.parse(conditionalQuotaBody({ ...row, name: 'edit' }, row.version));
  assert.deepEqual(saved.conditions, conditions);
  assert.equal(saved.window_type, 'sliding');
  assert.equal(saved.group_by, current.group_by);
  assert.equal(read({ conditions: [{ dimension: 'team', operator: '==', value: '@platform' }] })
    .conditions[0].value, '@platform');
  for (const bad of [{ window: 'second' }, { window_type: 'other' }, { window_type: null },
    { conditions: null }, { conditions: Array(9).fill(conditions[0]) },
    { conditions: [{ logic: 'and', children: [] }] },
    { conditions: [{ ...conditions[0], negate: 1 }] },
    { conditions: [{ dimension: 'member', operator: '~~', value: '.' }] },
    { conditions: [{ dimension: 'header:caller', operator: '==', value: 'foo' }] },
    { conditions: [{ dimension: 'model', operator: 'in', value: [2] }] },
    { conditions: [{ dimension: 'member', operator: 'in', value: ['good', 'bad\0id'] }] },
    { conditions: [{ dimension: 'caller', operator: '~=', value: 'a'.repeat(65) }] },
    { conditions: [{ dimension: 'provider', operator: '==', value: 'a'.repeat(37) }] },
    { conditions: [{ dimension: 'model', operator: '==', value: ['m'] }] },
    { conditions: [{ dimension: 'model', operator: '==', value: 'm', extra: true }] }]) {
    assert.throws(() => read(bad));
    assert.throws(() => conditionalQuotaBody({ ...row, ...bad }, row.version));
  }
});

test('conditional quota member filter survives edits independently of grouping and other selectors', () => {
  const member = 'User_' + 'a'.repeat(31);
  const policy = { id: 'p', version: 1, name: 'member', enabled: true, group_by: 'team',
    window: 'hour', max_requests: 10, schedules: [] };
  const read = (member_id) => readConditionalQuotas(JSON.stringify({
    items: [{ ...policy, match: { member_id, model_id: 'm' } }],
  }))[0];
  const row = read(member);
  const save = (member_id) => JSON.parse(conditionalQuotaBody({
    ...row, match: { ...row.match, member_id },
  }, row.version));
  assert.deepEqual(row.match, { member_id: member, model_id: 'm' });
  assert.deepEqual(save(' ' + member + ' ').match, row.match);
  assert.equal(save(member).group_by, 'team');
  assert.deepEqual(save('').match, { model_id: 'm' });
  for (const invalid of [123, null, true, ['other'], 'other member', member + 'b']) {
    assert.throws(() => read(invalid));
    assert.throws(() => save(invalid));
  }
});

test('quota editor offers both window modes and nested condition controls', () => {
  const page = readFileSync(new URL('../src/pages/LlmConditionalQuotas.tsx', import.meta.url), 'utf8');
  assert.match(page, /name="window_type"/);
  assert.match(page, /name="conditions"/);
  assert.ok(page.includes("t('llmQuotaAddCondition')"));
  assert.ok(page.includes("t('llmQuotaAddGroup')"));
  assert.ok(page.includes("t('llmQuotaNegate')"));
  assert.ok(page.includes("t('llmQuotaSliding')"));
});

test('only team policy forms expose the member selector with its own help and table label', () => {
  const page = readFileSync(new URL('../src/pages/LlmConditionalQuotas.tsx', import.meta.url), 'utf8');
  assert.ok(page.includes("member_id: 'llmBudgetMember'"));
  assert.match(page, /path\.startsWith\('\/teams\/'\) && <Form\.Item name=\{\['match', 'member_id'\]\}/);
  assert.ok(page.includes("extra={t('llmQuotaMemberHelp')}"));
});

test('conditional quota dimensions survive editing and invalid groups are rejected in full', () => {
  const policy = { id: 'p', version: 1, name: 'by region', enabled: true, match: {}, window: 'hour',
    max_requests: 10, schedules: [], group_by: ['model', 'member', 'provider', 'provider_key', 'tag:zone', 'api_key'] };
  const read = (group_by) => readConditionalQuotas(JSON.stringify({ items: [{ ...policy, group_by }] }))[0];
  const row = read(policy.group_by);
  assert.deepEqual(row.group_by, ['model', 'member', 'provider', 'provider_key', 'tag:zone', 'caller']);
  assert.deepEqual(JSON.parse(conditionalQuotaBody(row, row.version)).group_by, row.group_by);
  for (const group_by of [[], null, ['member', 'bad'], ['tag:'], ['tag:Zone'], ['caller', 'api_key'],
    ['tag:a', 'tag:a'], [null], Array.from({ length: 9 }, (_, n) => 'tag:k' + n)]) {
    assert.throws(() => read(group_by));
    assert.throws(() => conditionalQuotaBody({ ...row, group_by }));
  }
});
