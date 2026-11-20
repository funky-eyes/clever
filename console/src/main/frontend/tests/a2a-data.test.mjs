import test from 'node:test';
import assert from 'node:assert/strict';
import { agentPayload, invokePayload, readAgents } from '../src/a2a-data.ts';

const fields = { name: 'agent', endpoint_url: 'https://agent.example/a2a', agent_type: 'jsonrpc', protocol_version: '1.0', enabled: true, visibility: 'private', auth_type: 'bearer' };
const existing = { id: '1', version: 7, auth_type: 'bearer', auth_configured: true };
test('updates retain credentials without echoing them, rotate explicitly, and reject incomplete scheme changes', () => {
  const retained = agentPayload(fields, existing);
  assert.equal(retained.version, 7);
  assert.equal('auth_config' in retained, false);
  assert.deepEqual(agentPayload({ ...fields, token: 'new secret' }, existing).auth_config, { token: 'new secret' });
  assert.throws(() => agentPayload({ ...fields, auth_type: 'basic', username: 'user' }, existing), /credential_required/);
  const clear = agentPayload({ ...fields, auth_type: 'none' }, existing);
  assert.equal(clear.auth_type, 'none');
  assert.equal('auth_config' in clear, false);
});
test('invoke accepts JSON-RPC positional and named parameters, rejects scalar input', () => {
  assert.deepEqual(invokePayload('', '[1,2]'), { parameters: [1, 2] });
  assert.deepEqual(invokePayload('  SendMessage  ', '{"x":1}'), { method: 'SendMessage', parameters: { x: 1 } });
  for (const value of ['null', 'true', '1', '"x"', '{']) assert.throws(() => invokePayload('', value), /invalid_parameters/);
});
test('invalid list responses never appear as an empty agent catalog', () => {
  assert.deepEqual(readAgents([]), []);
  for (const value of ['<html>', {}, [null], [{ id: '1' }]]) assert.throws(() => readAgents(value), /invalid_response/);
});
