import test from 'node:test';
import assert from 'node:assert/strict';
import { gatewayPayload, readGateways } from '../src/gateway-data.ts';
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
  assert.deepEqual(clear.add_headers, {}); assert.equal(clear.oauth_config, null);
  assert.throws(() => gatewayPayload({ ...fields, auth_type: 'oauth' }, existing), /secret_required/);
  const oauth = gatewayPayload({ ...fields, auth_type: 'oauth', oauth_json: '{"grant_type":"client_credentials"}' }, existing);
  assert.deepEqual(oauth.oauth_config, { grant_type: 'client_credentials' });
});
test('invalid list responses never appear as an empty gateway catalog', () => {
  assert.deepEqual(readGateways([]), []);
  for (const value of ['<html>', {}, [null], [{ id: '1' }]]) assert.throws(() => readGateways(value), /invalid_response/);
});
