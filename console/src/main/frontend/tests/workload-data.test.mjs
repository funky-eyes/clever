import test from 'node:test';
import assert from 'node:assert/strict';
import { workloadPayload, readWorkloads, readCredentials } from '../src/workload-data.ts';
test('scope payload distinguishes empty from unrestricted and includes version', () => {
  const form = { name: ' A ', kind: 'agent', enabled: true, permissions: [], all_teams: false, teams: [], all_servers: true, servers: [] };
  assert.deepEqual(workloadPayload(form, 3), { name:'A', kind:'agent', enabled:true, permissions:[], all_teams:false, teams:[], all_servers:true, version:3 });
});
test('readers reject inconsistent scopes and strip unexpected credential secrets', () => {
  const row = { id:'a', name:'n', kind:'agent', permissions:[], all_teams:true, teams:null, all_servers:false, servers:[], enabled:true, version:0 };
  assert.equal(readWorkloads([row])[0].all_teams, true);
  assert.throws(() => readWorkloads([{...row, teams: []}]));
  const metadata = readCredentials([{id:'x', workload_id:'a', name:'n', issued_at:1, expires_at:2, revoked_at:null, token:'secret'}]);
  assert.equal(Object.hasOwn(metadata[0], 'token'), false);
});
