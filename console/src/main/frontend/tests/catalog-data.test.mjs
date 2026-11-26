import test from 'node:test';
import assert from 'node:assert/strict';
import { readCatalog, catalogPayload, parseJsonShape } from '../src/catalog-data.ts';

test('catalog lists distinguish local and gateway entries and reject malformed records', () => {
  const local = { id: 'local', name: 'tool', gateway_id: null, version: 0, enabled: true, visibility: 'private' };
  const remote = { id: 'remote', name: 'remote', gateway_id: 'gw', enabled: true, visibility: 'public' };
  assert.deepEqual(readCatalog([local, remote]), [local, remote]);
  assert.equal(readCatalog([{ ...remote, name: undefined, uri: 'file:///a' }])[0].name, 'file:///a');
  for (const bad of [null, {}, [{...local, version: undefined}], [{...remote, enabled: 'true'}]]) {
    assert.throws(() => readCatalog(bad));
  }
});

test('local updates include optimistic version but never write masked headers', () => {
  const fields = { name: 'lookup', visibility: 'private', enabled: true, url: 'https://example.test',
    request_type: 'POST', input_schema: '{"type":"object"}', headers: '' };
  assert.deepEqual(catalogPayload('tools', fields, 3), { name: 'lookup', description: null,
    visibility: 'private', enabled: true, team_id: null, version: 3, url: 'https://example.test', request_type: 'POST',
    input_schema: { type: 'object' } });
  assert.deepEqual(catalogPayload('tools', {...fields, headers: '{"X-Api-Key":"new"}'}).headers, {'X-Api-Key':'new'});
  assert.throws(() => catalogPayload('tools', {...fields, input_schema: '[]'}));
  assert.throws(() => parseJsonShape('{}', 'array'));
});

test('tool header rows preserve unchanged secrets and send explicit patches', () => {
  const fields = { name: 'lookup', visibility: 'private', enabled: true, url: 'https://example.test',
    request_type: 'POST', input_schema: '{"type":"object"}', header_entries: [
      { name: 'Authorization', value: '', original_name: 'Authorization' },
      { name: 'X-Trace', value: 'new', original_name: 'X-Trace' },
    ], header_removals: ['Authorization'] };
  const payload = catalogPayload('tools', fields, 7);
  assert.deepEqual(payload.headers_patch, { 'X-Trace': 'new' });
  assert.deepEqual(payload.headers_remove, ['Authorization']);
  assert.throws(() => catalogPayload('tools', { ...fields, header_entries: [
    { name: 'X-Trace', value: 'one' }, { name: 'x-trace', value: 'two' },
  ] }, 7), /invalid_headers/);
});

test('prompt argument rows validate typed fields and retain extension metadata', () => {
  const payload = catalogPayload('prompts', { name: 'p', visibility: 'private', enabled: true,
    template: 'Hello {{name}}', prompt_arguments: [
      { name: 'name', title: 'Name', description: 'A name', required: true, 'x-ui': { widget: 'text' } },
    ] });
  assert.deepEqual(payload.arguments, [{ 'x-ui': { widget: 'text' }, name: 'name', title: 'Name', description: 'A name', required: true }]);
  assert.throws(() => catalogPayload('prompts', { name: 'p', visibility: 'private', enabled: true,
    template: 'Hello', prompt_arguments: [{ name: 'x', required: 'yes' }] }), /invalid_prompt_arguments/);
});

test('execution requires an enabled tool with a real object schema for local or federated entries', async () => {
  const { toolInvocationTarget } = await import('../src/catalog-data.ts');
  const base = { id:'x', name:'test', gateway_id:null, version:0, enabled:true, visibility:'private' };
  for (const gateway_id of [null, 'gw-1']) {
    const entry = { ...base, gateway_id, inputSchema: { type:'object' } };
    assert.deepEqual(toolInvocationTarget(entry), { name:'test', inputSchema: { type:'object' } });
    for (const value of [undefined, null, [], 'schema']) assert.equal(toolInvocationTarget({ ...entry, inputSchema:value }), null);
    assert.equal(toolInvocationTarget({ ...entry, enabled:false }), null);
    assert.equal(toolInvocationTarget({ ...entry, name:' ' }), null);
  }
});
