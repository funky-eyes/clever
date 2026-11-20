import test from 'node:test';
import assert from 'node:assert/strict';
import { buildConfigurationImport, createImportApplyGuard, exportTypes, hasCompletedAt, isTerminalImport, parseObject, parseSelections, readConfigurationExport, readImportResult, readImportResultForMode } from '../src/import-export-data.ts';
import { isRawConfigurationExport } from '../src/raw-response.ts';

const identity = () => {};

test('configuration export routes preserve raw JSON while unrelated routes keep normal API semantics', () => {
  assert.equal(isRawConfigurationExport('/export?include_dependencies=true', 'GET'), true);
  assert.equal(isRawConfigurationExport('/export/selective?include_dependencies=false', 'POST'), true);
  for (const [path, method] of [['/export?include_dependencies=true', 'POST'], ['/export/selective?x=1', 'GET'],
    ['/export/status?x=1', 'GET'], ['/audit/export?x=1', 'GET'], ['/export-extra?x=1', 'GET']]) {
    assert.equal(isRawConfigurationExport(path, method), false);
  }
  const raw = '{\n "entities": {"tools": [{"input_schema": {"const": 9007199254740993, "minimum": 0.123456789012345678901}}]}\n}';
  assert.equal(readConfigurationExport(raw), raw);
  for (const invalid of [null, {}, '', '[]', 'null', '{"x":1} trailing']) assert.throws(() => readConfigurationExport(invalid));
});

test('configuration import envelope keeps original content for preview and apply without JSON injection', () => {
  const raw = '{ "entities": {"tools":[{"input_schema":{"const":9007199254740993,"minimum":0.123456789012345678901},"description":"}, \\"dry_run\\":false \\u4e2d"}]}}';
  // Validate the fixture independently so the string-escaping case is realistic JSON.
  assert.doesNotThrow(() => JSON.parse(raw));
  for (const dryRun of [true, false]) {
    const body = buildConfigurationImport(raw, dryRun, 'skip', { tools: ['tool/甲', 'a"b'] });
    assert.ok(body.includes('"import_data":' + raw));
    assert.ok(body.includes('9007199254740993'));
    assert.ok(body.includes('0.123456789012345678901'));
    const envelope = JSON.parse(body);
    assert.equal(envelope.dry_run, dryRun);
    assert.equal(envelope.conflict_strategy, 'skip');
    assert.deepEqual(envelope.selected_entities, { tools: ['tool/甲', 'a"b'] });
    assert.equal(envelope.import_data.entities.tools[0].description, '}, "dry_run":false 中');
  }
  for (const raw of ['[]', 'null', '{"x":1},"dry_run":false', '{"x":1} trailing']) {
    assert.throws(() => buildConfigurationImport(raw, true, 'skip'));
  }
});

function memoryStorage() {
  const values = new Map();
  return {
    values,
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key),
  };
}

test('explicit selection never maps an empty array to all entities', () => {
  assert.deepEqual(parseSelections('{"servers":[" one "]}', exportTypes), { servers: ['one'] });
  for (const input of ['{}', '{"servers":[]}', '{"servers":[" "]}', '{"wrong":["a"]}', '[]']) assert.throws(() => parseSelections(input, exportTypes));
  for (const input of ['[]', 'null', 'false']) assert.throws(() => parseObject(input));
});

test('an apply response cannot be identified using a dry-run result', () => {
  const preview = { import_id: 'b5dd55f9-5ec0-41eb-9835-04cd855e4f29', status: 'validated', dry_run: true, progress: {}, errors: [], warnings: [] };
  assert.equal(readImportResultForMode(preview, true).import_id, preview.import_id);
  assert.throws(() => readImportResultForMode(preview, false));
  const applied = { ...preview, import_id: 'acdd55f9-5ec0-41eb-9835-04cd855e4f29', dry_run: false, status: 'completed' };
  assert.equal(readImportResultForMode(applied, false).import_id, applied.import_id);
  assert.throws(() => readImportResultForMode({ ...applied, status: 'validated' }, false));
});

test('running execution remains blocked until a matching completed status is verified', () => {
  const storage = memoryStorage(), guard = createImportApplyGuard(storage);
  const id = 'acdd55f9-5ec0-41eb-9835-04cd855e4f29';
  const progress = { total: 2, processed: 2, created: 1, updated: 0, skipped: 1, failed: 0 };
  const running = { import_id: id, dry_run: false, status: 'running', progress, errors: [], warnings: [], completed_at: null };
  const terminal = { ...running, status: 'completed', completed_at: '2026-11-20T01:02:03Z' };
  const issue = guard.begin();
  assert.equal(isTerminalImport(readImportResultForMode(running, false)), false);
  guard.running(issue, id, identity);
  guard.acknowledge(identity);
  assert.equal(guard.blocked(), true);
  assert.equal(guard.executionId(identity), id);
  const anotherIdentity = () => {};
  assert.equal(guard.executionId(anotherIdentity), null);
  assert.equal(guard.completeFromStatus(terminal, anotherIdentity), false);
  assert.deepEqual([...storage.values.values()], ['true']);
  for (const invalid of [running, { ...terminal, import_id: 'bcdd55f9-5ec0-41eb-9835-04cd855e4f29' },
    { ...terminal, dry_run: true }, { ...terminal, completed_at: null },
    { ...terminal, progress: {} }, { ...terminal, progress: { ...progress, failed: 1 } }]) {
    assert.equal(guard.completeFromStatus(invalid, identity), false);
    assert.equal(guard.blocked(), true);
  }
  assert.equal(hasCompletedAt(terminal), true);
  assert.equal(guard.completeFromStatus(terminal, identity), true);
  assert.equal(guard.blocked(), false);
  assert.equal(guard.executionId(identity), null);
});

test('reloading retains only the boolean warning, never the execution ID', () => {
  const storage = memoryStorage(), guard = createImportApplyGuard(storage);
  const issue = guard.begin();
  guard.running(issue, 'acdd55f9-5ec0-41eb-9835-04cd855e4f29', identity);
  const reloaded = createImportApplyGuard(storage);
  assert.equal(reloaded.executionId(identity), null);
  assert.equal(reloaded.needsReview(), true);
  assert.equal(reloaded.blocked(), true);
});

test('an interrupted apply blocks another apply until acknowledged, including stale completions', () => {
  const guard = createImportApplyGuard(memoryStorage());
  const first = guard.begin();
  assert.notEqual(first, null);
  assert.equal(guard.begin(), null);
  guard.unknown(first);
  assert.equal(guard.blocked(), true);
  guard.complete(first); // a late response after navigation cannot clear uncertainty
  assert.equal(guard.blocked(), true);
  guard.acknowledge(identity);
  const second = guard.begin();
  assert.notEqual(second, null);
  guard.complete(first);
  assert.equal(guard.blocked(), true);
  guard.complete(second);
  assert.equal(guard.blocked(), false);
});

test('reload recovers a boolean-only pending marker until reviewed or completed', () => {
  const storage = memoryStorage();
  const first = createImportApplyGuard(storage);
  const issue = first.begin();
  assert.notEqual(issue, null);
  assert.deepEqual([...storage.values.values()], ['true']);
  const reloaded = createImportApplyGuard(storage);
  assert.equal(reloaded.needsReview(), true);
  assert.equal(reloaded.blocked(), true);
  reloaded.acknowledge(identity);
  assert.equal(reloaded.blocked(), false);
  const next = reloaded.begin();
  reloaded.complete(next);
  assert.equal(storage.values.size, 0);
  assert.equal(createImportApplyGuard(storage).blocked(), false);
});

test('storage access failures disable apply before it can be sent', () => {
  const unreadable = createImportApplyGuard({ getItem() { throw new Error(); }, setItem() {}, removeItem() {} });
  assert.equal(unreadable.storageAvailable(), false);
  assert.equal(unreadable.begin(), null);
  const unwritable = createImportApplyGuard({ getItem() { return null; }, setItem() { throw new Error(); }, removeItem() {} });
  assert.equal(unwritable.begin(), null);
  assert.equal(unwritable.storageAvailable(), false);
  assert.equal(unwritable.blocked(), true);
  const unreadableWrite = createImportApplyGuard({ getItem() { return null; }, setItem() {}, removeItem() {} });
  assert.equal(unreadableWrite.begin(), null); // Written value must be observable before sending.
  assert.equal(unreadableWrite.storageAvailable(), false);
  const storage = memoryStorage();
  storage.removeItem = () => { throw new Error(); };
  const cannotClear = createImportApplyGuard(storage);
  const issue = cannotClear.begin();
  cannotClear.complete(issue);
  assert.equal(cannotClear.storageAvailable(), false);
  assert.equal(cannotClear.blocked(), true);
  assert.equal(createImportApplyGuard(storage).needsReview(), true);
});
test('import result requires structured progress and typed diagnostics', () => {
  const result = { import_id: 'b5dd55f9-5ec0-41eb-9835-04cd855e4f29', status: 'validated', dry_run: true, progress: { total: 2 }, errors: [], warnings: [] };
  assert.equal(readImportResult(result).status, 'validated');
  for (const invalid of [{...result, progress: {total: -1}}, {...result, errors: [0]}, {...result, dry_run: 'true'}]) assert.throws(() => readImportResult(invalid));
  const sanitized = readImportResult({ ...result, errors: ['secret in input'], warnings: ['other secret'], progress: { total: 2, extra: 1 } });
  assert.deepEqual(sanitized.errors, ['']);
  assert.deepEqual(sanitized.warnings, ['']);
  assert.deepEqual(sanitized.progress, { total: 2 });
});
