import test from 'node:test';
import assert from 'node:assert/strict';
import { bindingRequest } from '../src/plugin-data.ts';
const fields = { target: 'lookup', plugin_id: 'policy', mode: 'enforce', priority: 50, config: '{}' };
test('binding requests target the explicitly selected team and preserve distinct API contracts', () => {
  assert.deepEqual(bindingRequest('tool', 'team-1', fields).body, { teams: { 'team-1': { policies: [{
    tool_names: ['lookup'], plugin_id: 'policy', mode: 'enforce', priority: 50, config: {} }] } } });
  const agent = bindingRequest('agent', 'team/1', fields);
  assert.match(agent.path, /team_id=team%2F1/);
  assert.equal(agent.body.agent_name, 'lookup');
  assert.equal(agent.body.on_error, 'fail');
  assert.throws(() => bindingRequest('tool', '', fields));
  assert.throws(() => bindingRequest('tool', 'x', { ...fields, config: '[]' }));
});
