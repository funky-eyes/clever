import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createWorkloadMutationGuard, workloadMutationGuard } from '../src/workload-mutation-guard.ts';

test('unknown mutations require a fresh read followed by explicit review', () => {
  const guard = createWorkloadMutationGuard();
  const before = guard.readStarted('workloads');
  assert.equal(guard.begin('workloads', 'workloads.update'), true);
  const during = guard.readStarted('workloads');
  guard.unknown('workloads');
  assert.equal(guard.readFinished('workloads', before), false);
  assert.equal(guard.readFinished('workloads', during), false);
  guard.acknowledge('workloads', true);
  assert.equal(guard.canWrite('workloads', 'workloads.update'), false);
  assert.equal(guard.readFinished('workloads', guard.readStarted('workloads')), true);
  assert.equal(guard.canWrite('workloads', 'workloads.update'), false);
  guard.acknowledge('workloads', true);
  assert.equal(guard.canWrite('workloads', 'workloads.update'), true);
});

test('accepted writes need a new list, and scopes and login are isolated', () => {
  const a = async () => ({}), b = async () => ({});
  const guard = workloadMutationGuard(a);
  assert.equal(guard.begin('credentials:one', 'workloads.credentials.revoke'), true);
  const during = guard.readStarted('credentials:one');
  guard.accepted('credentials:one');
  assert.equal(guard.readFinished('credentials:one', during), false);
  assert.equal(guard.canWrite('credentials:one', 'workloads.credentials.revoke'), false);
  assert.equal(workloadMutationGuard(a).canWrite('credentials:one', 'workloads.credentials.revoke'), false);
  assert.equal(guard.canWrite('credentials:two', 'workloads.credentials.revoke'), true);
  assert.equal(workloadMutationGuard(b).canWrite('credentials:one', 'workloads.credentials.revoke'), true);
  assert.equal(guard.readFinished('credentials:one', guard.readStarted('credentials:one')), true);
  assert.equal(guard.canWrite('credentials:one', 'workloads.credentials.revoke'), true);
  guard.denySession();
  assert.equal(guard.canWrite('workloads', 'workloads.update'), false);
  assert.equal(guard.canWrite('credentials:one', 'workloads.credentials.revoke'), false);
  assert.equal(workloadMutationGuard(a).denied(), true);
  assert.equal(workloadMutationGuard(b).denied(), false);
});

test('403 is limited to its write permission while reads can be reauthorized', () => {
  const guard = createWorkloadMutationGuard();
  const stale = guard.readStarted('workloads');
  guard.denyRead('workloads');
  assert.equal(guard.readFinished('workloads', stale), false);
  assert.equal(guard.readFinished('workloads', guard.readStarted('workloads')), true);
  assert.equal(guard.begin('workloads', 'workloads.update'), true);
  guard.unknown('workloads');
  guard.denyRead('workloads');
  guard.denyWrite('workloads.update');
  assert.equal(guard.readFinished('workloads', guard.readStarted('workloads')), true);
  guard.acknowledge('workloads', true);
  assert.equal(guard.canWrite('workloads', 'workloads.update'), false);
  assert.equal(guard.canWrite('workloads', 'workloads.create'), true);
  assert.equal(guard.canWrite('workloads', 'workloads.delete'), true);
  guard.denyWrite('workloads.credentials.create');
  assert.equal(guard.canWrite('credentials:one', 'workloads.credentials.create'), false);
  assert.equal(guard.canWrite('credentials:one', 'workloads.credentials.revoke'), true);
  assert.equal(guard.denied(), false);
});

test('review for credential mutations is placed in the credential dialog', () => {
  const source = readFileSync(new URL('../src/pages/WorkloadsPage.tsx', import.meta.url), 'utf8');
  const start = source.indexOf('<Modal title={t(\'workloadCredentialTitle\')}');
  const end = source.indexOf('</Modal>', start);
  assert.ok(start >= 0 && end > start);
  assert.match(source.slice(start, end), /review\(credentialsScope\(selected\.id\)\)/);
  assert.match(source, /review\(workloadsScope\)/);
});

test('late responses cannot repopulate state after permission denial', () => {
  const source = readFileSync(new URL('../src/pages/WorkloadsPage.tsx', import.meta.url), 'utf8');
  assert.equal((source.match(/controller\.signal\.aborted \|\| mutationGuard\.denied\(\)/g) ?? []).length, 2);
  const issue = source.slice(source.indexOf('async function issue('), source.indexOf('function review('));
  assert.match(issue, /if \(mutationGuard\.denied\(\)\) \{ guard\.unknown\(issuedFor\); issuingId\.current = null; return; \}/);
  assert.ok(issue.indexOf('if (mutationGuard.denied())') < issue.indexOf('setToken(response.token)'));
});
