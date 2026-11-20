import test from 'node:test';
import assert from 'node:assert/strict';
import { readRegistryPage, registrationPayload, readRegistrationResult, redactRegistrationError } from '../src/registry-data.ts';
const entry = { id: 'example', name: 'Example', url: 'https://example.test/mcp', tags: [],
  is_registered: false, requires_oauth_config: false, is_available: true };
const page = { servers: [entry], total: 1, categories: [], auth_types: [], providers: [], all_tags: [] };
test('catalog list requires the backend response and registration state shape', () => {
  assert.deepEqual(readRegistryPage(page), page);
  for (const bad of [null, [], {}, { ...page, total: 0 }, { ...page, servers: [{ ...entry, is_registered: 'false' }] },
    { ...page, servers: [{ ...entry, tags: [4] }] }]) assert.throws(() => readRegistryPage(bad));
});
test('registration contains only supported fields and explicit team scope', () => {
  assert.deepEqual(registrationPayload({ name: ' example ', visibility: 'private', team_id: 'ignored', api_key: '' }),
    { name: 'example', visibility: 'private' });
  assert.deepEqual(registrationPayload({ name: 'example', visibility: 'team', team_id: ' t ', api_key: ' token ' }),
    { name: 'example', visibility: 'team', team_id: 't', api_key: 'token' });
  assert.throws(() => registrationPayload({ name: 'example', visibility: 'team' }));
});


test('registration outcome is correlated and distinguishes OAuth setup', () => {
  const result = { catalog_id: 'one', gateway_id: 'gateway-1', status: 'requires_oauth_config' };
  assert.equal(readRegistrationResult(result, 'one'), 'requires_oauth_config');
  assert.equal(readRegistrationResult({ ...result, status: 'registered' }, 'one'), 'registered');
  for (const invalid of [{ ...result, catalog_id: 'other' }, { ...result, gateway_id: '' },
    { ...result, status: 'success' }, null]) assert.throws(() => readRegistrationResult(invalid, 'one'));
});

test('registration errors never retain the submitted key', () => {
  assert.equal(redactRegistrationError('failed using my-secret', ' my-secret '), 'failed using ********');
  assert.equal(redactRegistrationError('failed', ''), 'failed');
});
