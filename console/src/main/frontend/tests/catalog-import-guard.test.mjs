import test from 'node:test';
import assert from 'node:assert/strict';
import { createCatalogImportGuard, readOpenApiImportResult } from '../src/catalog-import-guard.ts';

function memoryStorage() {
  const values = new Map();
  return { values, getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) };
}

test('unknown import needs a fresh tool list and explicit review', () => {
  const guard = createCatalogImportGuard(memoryStorage());
  const oldRead = guard.readStarted();
  const issue = guard.begin();
  assert.notEqual(issue, null);
  guard.unknown(issue);
  guard.listLoaded(oldRead);
  guard.acknowledge();
  assert.equal(guard.blocked(), true);
  guard.listLoaded(guard.readStarted());
  assert.equal(guard.reviewReady(), true);
  guard.acknowledge();
  assert.equal(guard.blocked(), false);
  const next = guard.begin();
  guard.complete(issue); // late previous completion cannot clear the new request
  assert.equal(guard.blocked(), true);
  guard.complete(next);
  assert.equal(guard.blocked(), false);
});

test('boolean marker survives reload and review readiness does not cross page lifetimes', () => {
  const storage = memoryStorage();
  createCatalogImportGuard(storage).begin();
  assert.deepEqual([...storage.values.values()], ['true']);
  const reloaded = createCatalogImportGuard(storage);
  assert.equal(reloaded.needsReview(), true);
  reloaded.listLoaded(reloaded.readStarted());
  reloaded.resetListReview();
  reloaded.acknowledge();
  assert.equal(reloaded.blocked(), true);
  reloaded.listLoaded(reloaded.readStarted());
  reloaded.acknowledge();
  assert.equal(storage.values.size, 0);
});

test('unavailable or unverifiable storage prevents any import request', () => {
  const guard = createCatalogImportGuard({ getItem() { return null; }, setItem() {}, removeItem() {} });
  assert.equal(guard.begin(), null);
  assert.equal(guard.storageAvailable(), false);
  assert.equal(guard.blocked(), true);
  const storage = memoryStorage();
  storage.removeItem = () => { throw new Error(); };
  const cannotClear = createCatalogImportGuard(storage);
  const issue = cannotClear.begin();
  cannotClear.complete(issue);
  assert.equal(cannotClear.blocked(), true);
  assert.equal(createCatalogImportGuard(storage).needsReview(), true);
});

test('only a complete response for the requested operation resolves an import', () => {
  const result = { dry_run: false, atomic: true, created: 1, updated: 0, skipped: 0, disabled: 0, tools: [{ id: 'id', name: 'tool', action: 'created', enabled: true }], warnings: [] };
  assert.equal(readOpenApiImportResult(result, false), result);
  assert.throws(() => readOpenApiImportResult({ ...result, dry_run: true }, false));
  assert.throws(() => readOpenApiImportResult({ ...result, created: '1' }, false));
  assert.throws(() => readOpenApiImportResult({ ...result, warnings: [null] }, false));
  assert.throws(() => readOpenApiImportResult({ ...result, tools: [] }, false));
  assert.throws(() => readOpenApiImportResult({ ...result, tools: [null] }, false));
});
