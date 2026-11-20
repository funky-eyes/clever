import test from 'node:test';
import assert from 'node:assert/strict';
import { readServers, serverPayload } from '../src/server-data.ts';

const form = { name: ' Demo ', enabled: true, visibility: 'team', team_id: ' team-1 ', tags: 'one, two', associated_a2a_agents: 'agent-1, agent-2' };
test('creation supplies associations while update preserves unobservable associations', () => {
  const created = serverPayload(form);
  assert.deepEqual(created.associated_a2a_agents, ['agent-1', 'agent-2']);
  assert.deepEqual(created.associated_tools, []);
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

test('association changes carry one resource and version, never the filtered association set', async () => {
  const { associationPayload } = await import('../src/server-data.ts');
  assert.deepEqual(associationPayload('a2a', 'add', 'agent-1', 5), { type: 'a2a', operation: 'add', id: 'agent-1', version: 5 });
  assert.deepEqual(associationPayload('grpc', 'remove', 'grpc-1', 0), { type: 'grpc', operation: 'remove', id: 'grpc-1', version: 0 });
  for (const kind of ['tool', 'resource', 'prompt']) assert.throws(() => associationPayload(kind, 'add', 'x', 1));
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
