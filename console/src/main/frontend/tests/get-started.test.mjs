import test from 'node:test';
import assert from 'node:assert/strict';
import { ApiHttpError } from '../src/api-error.ts';
import { loadStartOptions, initialSection, rememberStart } from '../src/get-started.ts';

const forbidden = new ApiHttpError(403, 'access denied');
async function read(fixtures, controller = new AbortController()) {
  const paths = [];
  const options = await loadStartOptions(async (path, init) => {
    assert.equal(init.signal, controller.signal);
    assert.equal(init.cache, 'no-store');
    assert.equal(init.method ?? 'GET', 'GET');
    paths.push(path);
    const entry = fixtures[path];
    if (entry instanceof Error) throw entry;
    return entry;
  }, controller.signal);
  return { paths, options };
}

test('empty lists still offer the three read-only starting points', async () => {
  const { paths, options } = await read({ '/llm/providers': { items: [] }, '/tools?limit=1': [], '/gateways?limit=1': [] });
  assert.equal(paths.length, 3);
  assert.deepEqual(options, { model: 'platform', mcp: true, rest: true, failed: false });
});

test('team navigation survives platform denial, without exposing denied destinations', async () => {
  const { options } = await read({ '/llm/providers': forbidden, '/teams': { teams: [], total: 0 },
    '/gateways?limit=1': forbidden, '/tools?limit=1': [] });
  assert.deepEqual(options, { model: 'teams', mcp: false, rest: true, failed: false });
});

test('denied lists are distinct from malformed data and dependency errors', async () => {
  const denied = await read({ '/llm/providers': forbidden, '/teams': forbidden,
    '/gateways?limit=1': forbidden, '/tools?limit=1': forbidden });
  assert.deepEqual(denied.options, { model: null, mcp: false, rest: false, failed: false });
  for (const error of [null, new ApiHttpError(503, 'unavailable'), new Error('offline')]) {
    const { paths, options } = await read({ '/llm/providers': error, '/gateways?limit=1': [{}], '/tools?limit=1': [] });
    assert.equal(paths.includes('/teams'), false);
    assert.deepEqual(options, { model: null, mcp: false, rest: true, failed: true });
  }
});

test('aborted platform reads cannot trigger a follow-up team read', async () => {
  const controller = new AbortController();
  const paths = [];
  await loadStartOptions(async path => { paths.push(path); controller.abort(); throw forbidden; }, controller.signal);
  assert.equal(paths.includes('/teams'), false);
});

test('only a browser preference survives, even when storage is unavailable or malformed', () => {
  const record = new Map();
  const storage = { getItem: k => record.get(k), setItem: (k, v) => record.set(k, v) };
  assert.equal(initialSection(storage), 'start');
  rememberStart(storage);
  assert.deepEqual([...record], [['clever.console.started', '1']]);
  assert.equal(initialSection(storage), 'gateways');
  storage.setItem('clever.console.started', 'other');
  assert.equal(initialSection(storage), 'start');
  const blocked = { getItem() { throw Error(); }, setItem() { throw Error(); } };
  rememberStart(blocked);
  assert.equal(initialSection(blocked), 'start');
});
