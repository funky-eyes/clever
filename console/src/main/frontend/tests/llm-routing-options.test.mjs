import test from 'node:test';
import assert from 'node:assert/strict';
import { validHashSources, validTargetRetries, hashSourcesForSave, routingControls } from '../src/llm-routing-options.ts';

test('retain hash order and remove stale header names on source type changes', () => {
  const sources = [{ type: 'header', name: 'X-Route' }, { type: 'cookie', name: 'sid' }, { type: 'api_key' }, { type: 'client_ip' }];
  assert.equal(validHashSources(sources), true);
  assert.deepEqual(hashSourcesForSave(sources), sources);
  assert.deepEqual(hashSourcesForSave([{ type: 'api_key', name: 'stale' }]), [{ type: 'api_key' }]);
  assert.equal(hashSourcesForSave([]), null);
  assert.equal(validHashSources(undefined), true);
  for (const bad of [null, {}, [null], ['cookie'], [{ type: 'user' }], [{ type: 'cookie' }],
    [{ type: 'header', name: ' ' }], [{ type: 'api_key', name: 'x' }],
    [sources[0], { type: 'header', name: 'x-route' }], Array(9).fill(sources[1])])
    assert.equal(validHashSources(bad), false);
});
test('zero disables inherited retries and limits stop at five', () => {
  for (const v of [0, 1, 5, undefined]) assert.equal(validTargetRetries(v), true);
  for (const v of [-1, 6, 0.5, null, '1']) assert.equal(validTargetRetries(v), false);
});

test('hash sources and target retries require inference routing, independent of classifier timeouts', () => {
  for (const capability of ['chat', 'responses_auto', 'embeddings', 'transcription']) {
    assert.deepEqual(routingControls(capability), { showTimeouts: true, showRoutingOptions: true });
  }
  assert.deepEqual(routingControls('semantic_classifier'), { showTimeouts: true, showRoutingOptions: false });
  for (const capability of ['files', 'batch', 'fine_tuning', 'video', 'realtime', 'fun_asr', 'passthrough']) {
    assert.deepEqual(routingControls(capability), { showTimeouts: false, showRoutingOptions: false });
  }
});
