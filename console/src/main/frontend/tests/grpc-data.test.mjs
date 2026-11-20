import test from 'node:test';
import assert from 'node:assert/strict';
import { grpcPayload, readGrpcServices } from '../src/grpc-data.ts';
const fields = { name:'svc', target:'localhost:50051', reflection_enabled:true, tls_enabled:true, enabled:true, timeout_ms:30000, max_message_bytes:4194304, visibility:'private' };
test('keeps hidden metadata on normal update, replaces or clears only on request', () => {
  const retained = grpcPayload(fields, {version: 4});
  assert.equal(retained.version, 4); assert.equal('grpc_metadata' in retained, false);
  assert.deepEqual(grpcPayload({...fields, metadata_json:'{"authorization":"Bearer rotated"}'}, {version:4}).grpc_metadata, {authorization:'Bearer rotated'});
  assert.deepEqual(grpcPayload({...fields, metadata_json:'{}'}, {version:4}).grpc_metadata, {});
  for (const value of ['[]', '{"X-Test":"v"}', '{"grpc-timeout":"1"}', '{"key":1}', '{"key":"********"}']) assert.throws(() => grpcPayload({...fields, metadata_json:value}), /metadata_invalid/);
});
test('rejects key-only TLS config and clears certificate paths on switching TLS off', () => {
  assert.throws(() => grpcPayload({...fields, tls_key_path:'/secret/key'}), /tls_invalid/);
  const cleared = grpcPayload({...fields, tls_enabled:false, tls_cert_path:'/cert', tls_key_path:'/secret/key'}, {version:4});
  assert.equal(cleared.tls_cert_path, null); assert.equal(cleared.tls_key_path, null);
});
test('invalid list responses never appear as an empty service catalog', () => {
  assert.deepEqual(readGrpcServices([]), []);
  for (const value of ['<html>', {}, [null], [{ id: '1' }]]) assert.throws(() => readGrpcServices(value), /invalid_response/);
  const valid = { ...fields, id: '1', description: null, tls_cert_path: null, tls_key_path: null,
    grpc_metadata_configured: false, tags: [], team_id: null, reachable: false, method_count: 0, version: 1 };
  assert.deepEqual(readGrpcServices([valid]), [valid]);
});
