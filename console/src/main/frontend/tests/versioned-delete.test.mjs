import test from 'node:test';
import assert from 'node:assert/strict';
import { versionedDeletePath } from '../src/versioned-delete.ts';

test('delete sends the selected record version and encodes the target as one path segment', () => {
  assert.equal(versionedDeletePath('a2a', 'a/b?', 13), '/a2a/a%2Fb%3F?expected_version=13');
  assert.equal(versionedDeletePath('gateways', 'gw', 0), '/gateways/gw?expected_version=0');
  assert.equal(versionedDeletePath('servers', 'srv/?', 7), '/servers/srv%2F%3F?expected_version=7');
  for (const version of [-1, 1.2, Number.MAX_SAFE_INTEGER + 1, NaN]) {
    assert.throws(() => versionedDeletePath('a2a', 'id', version));
  }
});
