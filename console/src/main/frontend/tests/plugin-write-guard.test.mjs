import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createPluginWriteGuard, pluginWriteGuard } from '../src/plugin-write-guard.ts';

test('unknown writes require a fresh read and explicit review before retry', () => {
  const guard = createPluginWriteGuard();
  const staleBefore = guard.readStarted('team-a');
  assert.equal(guard.begin('team-a'), true);
  const staleDuring = guard.readStarted('team-a');
  guard.unknown('team-a');
  assert.equal(guard.readFinished('team-a', staleBefore), false);
  assert.equal(guard.readFinished('team-a', staleDuring), false);
  guard.acknowledge('team-a', true);
  assert.equal(guard.canWrite('team-a'), false);
  assert.equal(guard.readFinished('team-a', guard.readStarted('team-a')), true);
  assert.equal(guard.canWrite('team-a'), false);
  assert.equal(guard.needsReview('team-a'), true);
  guard.acknowledge('team-a', true);
  assert.equal(guard.canWrite('team-a'), true);
  assert.equal(guard.begin('team-a'), true);
});

test('accepted writes require a fresh read and stale response cannot clear the guard', () => {
  const guard = createPluginWriteGuard();
  assert.equal(guard.begin('global'), true);
  const whilePending = guard.readStarted('global');
  guard.accepted('global');
  assert.equal(guard.readFinished('global', whilePending), false);
  assert.equal(guard.canWrite('global'), false);
  assert.equal(guard.readFinished('global', guard.readStarted('global')), true);
  assert.equal(guard.canWrite('global'), true);
});

test('aborted page writes survive remount, with scope and identity isolation', () => {
  const api = async () => ({}), another = async () => ({});
  const guard = pluginWriteGuard(api);
  assert.equal(guard.begin('team-a'), true);
  guard.unknown('team-a');
  assert.equal(pluginWriteGuard(api).canWrite('team-a'), false);
  assert.equal(pluginWriteGuard(api).canWrite('team-b'), true);
  assert.equal(pluginWriteGuard(another).canWrite('team-a'), true);
  guard.denySession();
  assert.equal(pluginWriteGuard(api).denied(), true);
  assert.equal(pluginWriteGuard(api).canWrite('team-b'), false);
  assert.equal(pluginWriteGuard(another).canWrite('team-a'), true);
});

test('a scoped 403 permits re-reading without restoring denied write privileges or blocking other scopes', () => {
  const guard = createPluginWriteGuard();
  guard.denyRead('team-a');
  assert.equal(guard.canWrite('team-a'), false);
  assert.equal(guard.canWrite('team-b'), true);
  assert.equal(guard.canWrite('global'), true);
  assert.equal(guard.readFinished('team-a', guard.readStarted('team-a')), true);
  assert.equal(guard.canWrite('team-a'), true);
  assert.equal(guard.begin('team-a'), true);
  guard.unknown('team-a');
  guard.denyWrite('team-a');
  assert.equal(guard.readFinished('team-a', guard.readStarted('team-a')), true);
  guard.acknowledge('team-a', true);
  assert.equal(guard.canWrite('team-a'), false);
  assert.equal(guard.writeDenied('team-a'), true);
  assert.equal(guard.canWrite('team-b'), true);
  assert.equal(guard.canWrite('global'), true);
});

test('the plugin page places review controls alongside both affected scopes', () => {
  const source = readFileSync(new URL('../src/pages/PluginsPage.tsx', import.meta.url), 'utf8');
  assert.match(source, /review\(globalDomain\)/);
  assert.match(source, /selectedTeam && review\(selectedDomain\)/);
  assert.match(source, /!guard\.canWrite\(selectedDomain\)/);
  assert.match(source, /!guard\.canWrite\(globalDomain\)/);
});
