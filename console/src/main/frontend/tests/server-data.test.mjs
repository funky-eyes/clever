import test from 'node:test';
import assert from 'node:assert/strict';
import { canSafelyDeleteServer, readServers, safeServerDeletePath, serverPayload } from '../src/server-data.ts';

const form = { name: ' Demo ', enabled: true, visibility: 'team', team_id: ' team-1 ', tags: 'one, two', associated_tools: ['tool-1', 'tool-2'], associated_a2a_agents: ['agent-1', 'agent-2'] };
test('creation supplies associations while update preserves unobservable associations', () => {
  const created = serverPayload(form);
  assert.deepEqual(created.associated_a2a_agents, ['agent-1', 'agent-2']);
  assert.deepEqual(created.associated_tools, ['tool-1', 'tool-2']);
  assert.deepEqual(created.associated_resources, []);
  const updated = serverPayload(form, 5);
  assert.equal(updated.version, 5);
  assert.equal(updated.team_id, 'team-1');
  for (const key of ['associated_tools', 'associated_resources', 'associated_prompts', 'associated_a2a_agents', 'associated_grpc_services']) assert.equal(Object.hasOwn(updated, key), false);
  assert.equal(serverPayload({ ...form, visibility: 'public' }, 5).team_id, null);
});
test('server list validation rejects malformed projections', () => {
  const server = { id:'1', name:'demo', enabled:true, visibility:'private', version:0, tags:[], associated_tools:[], associated_resources:[], associated_prompts:[], associated_a2a_agents:[], associated_grpc_services:[] };
  assert.equal(readServers([server])[0].id, '1');
  assert.throws(() => readServers({ servers: [server] }), TypeError);
  assert.throws(() => readServers([{ ...server, associated_a2a_agents: 'bad' }]), TypeError);
  assert.throws(() => readServers([{ ...server, version: 0.5 }]), TypeError);
});

test('safe deletion requires an incarnation and does not fall back to a legacy endpoint', () => {
  const server = { id: 's/?', version: 4, incarnation: 'D426F108-5C44-4D34-BA87-2FE5C9873F54' };
  assert.equal(safeServerDeletePath(server), '/servers/s%2F%3F/safe?expected_version=4&expected_incarnation=d426f108-5c44-4d34-ba87-2fe5c9873f54');
  assert.equal(canSafelyDeleteServer(server), true);
  for (const incarnation of [undefined, null, '', 'bad', 'd426f108-5c44-4d34-ba87-2fe5c9873f54\n']) {
    assert.equal(canSafelyDeleteServer({ incarnation }), false);
    assert.throws(() => safeServerDeletePath({ ...server, incarnation }), TypeError);
  }
  assert.throws(() => safeServerDeletePath({ ...server, version: -1 }), TypeError);
  assert.throws(() => safeServerDeletePath({ ...server, version: 1.2 }), TypeError);
  assert.throws(() => safeServerDeletePath({ ...server, id: '' }), TypeError);
});

test('legacy and malformed incarnations keep records visible without enabling delete', () => {
  const row = { id:'1', name:'demo', enabled:true, visibility:'private', version:0, tags:[], associated_tools:[], associated_resources:[], associated_prompts:[], associated_a2a_agents:[], associated_grpc_services:[] };
  for (const incarnation of [undefined, null, 42, 'not-a-uuid']) {
    const record = readServers([{ ...row, incarnation }])[0];
    assert.equal(record.name, 'demo');
    assert.equal(canSafelyDeleteServer(record), false);
  }
  const record = readServers([{ ...row, incarnation: 'D426F108-5C44-4D34-BA87-2FE5C9873F54' }])[0];
  assert.equal(record.incarnation, 'd426f108-5c44-4d34-ba87-2fe5c9873f54');
  assert.equal(canSafelyDeleteServer(record), true);
});

test('association changes carry one resource and version, never the filtered association set', async () => {
  const { associationPayload } = await import('../src/server-data.ts');
  assert.deepEqual(associationPayload('a2a', 'add', 'agent-1', 5), { type: 'a2a', operation: 'add', id: 'agent-1', version: 5 });
  assert.deepEqual(associationPayload('grpc', 'remove', 'grpc-1', 0), { type: 'grpc', operation: 'remove', id: 'grpc-1', version: 0 });
  for (const kind of ['tool', 'resource', 'prompt'])
    assert.deepEqual(associationPayload(kind, 'add', 'x', 1), { type: kind, operation: 'add', id: 'x', version: 1 });
  assert.throws(() => associationPayload('a2a', 'remove', ' ', 1));
  assert.throws(() => associationPayload('a2a', 'remove', 'x', 1.2));
  assert.throws(() => associationPayload('other', 'add', 'x', 1));
});
test('association candidates reject malformed responses and omit disabled or repeated IDs', async () => {
  const { readAssociationCandidates } = await import('../src/server-data.ts');
  assert.deepEqual(readAssociationCandidates([{ id: 'a', name: 'Agent', enabled: true }, { id: 'a', name: 'copy', enabled: true }, { id: 'b', enabled: false }]), [{ id: 'a', label: 'Agent' }]);
  assert.deepEqual(readAssociationCandidates([{ id: 'r', uri: 'file:///doc', enabled: true }]), [{ id: 'r', label: 'file:///doc' }]);
  assert.throws(() => readAssociationCandidates({ items: [] }));
  assert.throws(() => readAssociationCandidates([{ id: 'x' }]));
});

test('catalog association choices respect the selected service and visible associations', async () => {
  const { catalogAssociationOptions } = await import('../src/server-data.ts');
  const entries = [
    { id: 'a', name: 'A', gateway_id: 'g1', enabled: true },
    { id: 'b', name: 'B', gateway_id: 'g1', enabled: true },
    { id: 'c', name: 'C', gateway_id: 'g2', enabled: true },
    { id: 'd', name: 'D', gateway_id: null, enabled: true },
    { id: 'e', name: 'E', gateway_id: 'g1', enabled: false },
  ];
  assert.deepEqual(catalogAssociationOptions(entries, 'g1', ['a'], 'add'), [{ value: 'b', label: 'B (b)' }]);
  assert.deepEqual(catalogAssociationOptions(entries, 'g1', ['a'], 'remove'), [{ value: 'a', label: 'A (a)' }]);
  assert.deepEqual(catalogAssociationOptions(entries, '__local__', [], 'add'), [{ value: 'd', label: 'D (d)' }]);
  assert.deepEqual(catalogAssociationOptions(entries, undefined, [], 'add'), []);
});

test('association responses must identify the same server and a current version', async () => {
  const { validateAssociationResult } = await import('../src/server-data.ts');
  assert.doesNotThrow(() => validateAssociationResult({ id: 's', version: 4 }, 's', 3));
  assert.throws(() => validateAssociationResult('<html/>', 's', 3));
  assert.throws(() => validateAssociationResult({ id: 'other', version: 4 }, 's', 3));
  assert.throws(() => validateAssociationResult({ id: 's', version: 2 }, 's', 3));
  assert.throws(() => validateAssociationResult({ id: 's', version: 3 }, 's', 3));
  assert.throws(() => validateAssociationResult({ id: 's', version: 5 }, 's', 3));
  assert.throws(() => validateAssociationResult({ id: 's', version: Number.MAX_SAFE_INTEGER + 1 }, 's', Number.MAX_SAFE_INTEGER));
});
