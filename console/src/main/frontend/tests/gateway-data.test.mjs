import test from 'node:test';
import assert from 'node:assert/strict';
import { gatewayPayload, isValidGatewayEndpoint, normalizeGatewayEndpoint, readGateways } from '../src/gateway-data.ts';
const fields = { name: 'g', url: 'https://example.test/mcp', transport: 'STREAMABLEHTTP', gateway_mode: 'catalog', auth_type: 'static-bearer', enabled: true, visibility: 'private' };
const existing = { version: 3, auth_type: 'static-bearer', oauth_configured: false };
test('never resubmits masked headers and requires a real credential for replacement', () => {
  const retained = gatewayPayload(fields, existing);
  assert.equal(retained.version, 3);
  assert.equal('add_headers' in retained, false);
  assert.throws(() => gatewayPayload({ ...fields, headers_json: '{"Authorization":"********"}' }, existing), /invalid_json/);
  assert.throws(() => gatewayPayload({ ...fields, headers_json: '{"X-Custom":"x"}' }, existing), /secret_required/);
  assert.deepEqual(gatewayPayload({ ...fields, headers_json: '{"Authorization":"Bearer new"}' }, existing).add_headers, { Authorization: 'Bearer new' });
});
test('authentication switches clear old material and OAuth replacement is explicit', () => {
  const clear = gatewayPayload({ ...fields, auth_type: 'open' }, existing);
  assert.deepEqual(clear.add_headers_remove, ['Authorization']); assert.equal('add_headers' in clear, false);
  assert.equal(clear.oauth_config, null);
  assert.throws(() => gatewayPayload({ ...fields, auth_type: 'oauth' }, existing), /secret_required/);
  const oauth = gatewayPayload({ ...fields, auth_type: 'oauth', oauth_json: '{"grant_type":"client_credentials"}' }, existing);
  assert.deepEqual(oauth.oauth_config, { grant_type: 'client_credentials' });
});
test('header rows preserve unchanged secrets and send explicit patches and removals', () => {
  const gateway = { ...existing, version: 5, add_headers: { Authorization: 'Bearer old', 'X-Trace': 'secret' } };
  const unchanged = gatewayPayload({ ...fields, header_entries: [
    { name: 'Authorization', value: '', original_name: 'Authorization' },
    { name: 'X-Trace', value: '', original_name: 'X-Trace' },
  ] }, gateway);
  assert.equal('add_headers_patch' in unchanged, false);
  assert.equal('add_headers_remove' in unchanged, false);

  const patched = gatewayPayload({ ...fields, header_entries: [
    { name: 'Authorization', value: '', original_name: 'Authorization' },
    { name: 'X-Trace', value: 'new', original_name: 'X-Trace' },
  ], header_removals: ['X-Old'] }, gateway);
  assert.deepEqual(patched.add_headers_patch, { 'X-Trace': 'new' });
  assert.deepEqual(patched.add_headers_remove, ['X-Old']);
  assert.throws(() => gatewayPayload({ ...fields, header_entries: [
    { name: 'X-Trace', value: 'one' }, { name: 'x-trace', value: 'two' },
  ] }, gateway), /invalid_headers/);
});
test('gateway endpoint entry normalizes bare hosts and accepts only HTTP(S)', () => {
  assert.equal(normalizeGatewayEndpoint('example.test:8080/mcp'), 'http://example.test:8080/mcp');
  assert.equal(normalizeGatewayEndpoint('https://example.test/mcp'), 'https://example.test/mcp');
  assert.equal(isValidGatewayEndpoint('example.test:8080/mcp'), true);
  assert.equal(isValidGatewayEndpoint('ftp://example.test/mcp'), false);
});
test('removed upstream header names are a validated string list', () => {
  const payload = gatewayPayload({ ...fields, auth_type: 'open', remove_headers: [' X-Trace ', 'X-Request-ID'] }, existing);
  assert.deepEqual(payload.remove_headers, ['X-Trace', 'X-Request-ID']);
  assert.throws(() => gatewayPayload({ ...fields, remove_headers: ['X-Trace', 'x-trace'] }, existing), /invalid_headers/);
  assert.throws(() => gatewayPayload({ ...fields, remove_headers: ['Bad Header'] }, existing), /invalid_headers/);
});
test('invalid list responses never appear as an empty gateway catalog', () => {
  assert.deepEqual(readGateways([]), []);
  for (const value of ['<html>', {}, [null], [{ id: '1' }]]) assert.throws(() => readGateways(value), /invalid_response/);
});
