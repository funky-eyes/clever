import test from 'node:test';
import assert from 'node:assert/strict';
import { readRoots, rootPath } from '../src/roots-data.ts';

test('root paths survive one request-target decode and route trailing-slash normalization', () => {
  for (const uri of ['https://example.com/', 'https://example.com/path/', 'file:///safe/name%20one/', 'https://example.com/a%25b']) {
    const path = rootPath(uri);
    assert.equal(decodeURIComponent(path).slice('/roots/'.length, -1), uri);
    assert.equal(new URL('https://console.invalid' + path).search, '');
  }
});
test('root list rejects malformed records', () => {
  assert.deepEqual(readRoots([{ uri: 'https://example.com/', name: null }]), [{ uri: 'https://example.com/', name: null }]);
  for (const input of [null, {}, [null], [{uri: 'x'}], [{uri: 4, name: null}], [{uri: 'x', name: 4}]])
    assert.throws(() => readRoots(input), TypeError);
});
