import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createWorkloadIssueGuard, workloadIssueGuard } from '../src/workload-issue-guard.ts';

test('an interrupted issuance remains blocked through remount until a fresh credential list succeeds', () => {
  const api = async () => ({});
  const guard = workloadIssueGuard(api);
  const beforeIssue = guard.listStarted('workload-a');
  assert.equal(guard.begin('workload-a'), true);
  const duringIssue = guard.listStarted('workload-a');
  assert.equal(guard.begin('workload-a'), false);
  guard.unknown('workload-a'); // unmount/abort after dispatch
  const remounted = workloadIssueGuard(api);
  assert.equal(remounted.blocked('workload-a'), true);
  assert.equal(remounted.needsReview('workload-a'), true);
  assert.equal(remounted.listLoaded('workload-a', beforeIssue), false);
  assert.equal(remounted.listLoaded('workload-a', duringIssue), false);
  assert.equal(remounted.blocked('workload-a'), true); // failed or stale GET cannot unlock
  const afterIssue = remounted.listStarted('workload-a');
  assert.equal(remounted.listLoaded('workload-a', afterIssue), true);
  assert.equal(remounted.blocked('workload-a'), false);
  assert.equal(remounted.needsReview('workload-a'), true);
  assert.equal(remounted.begin('workload-a'), true);
  assert.equal(remounted.needsReview('workload-a'), false);
});

test('outcomes and credential-list generations are isolated by identity and workload', () => {
  const a = async () => ({});
  const b = async () => ({});
  const guard = workloadIssueGuard(a);
  assert.equal(guard.begin('one'), true);
  guard.unknown('one');
  assert.equal(guard.blocked('two'), false);
  assert.equal(workloadIssueGuard(b).blocked('one'), false);
  assert.notEqual(workloadIssueGuard(a), workloadIssueGuard(b));
  const other = createWorkloadIssueGuard();
  const started = other.listStarted('one');
  assert.equal(other.begin('one'), true);
  assert.equal(other.listLoaded('one', started), false);
  const during = other.listStarted('one');
  other.succeeded('one');
  assert.equal(other.listLoaded('one', during), false);
  assert.equal(other.listLoaded('one', other.listStarted('one')), true);
  other.lost('one');
  assert.equal(other.blocked('one'), true);
  assert.equal(other.needsReview('one'), true);
});

test('review controls live in the credential dialog and gate issuance', () => {
  const source = readFileSync(new URL('../src/pages/WorkloadsPage.tsx', import.meta.url), 'utf8');
  const start = source.indexOf('<Modal title={t(\'workloadCredentialTitle\')}');
  const end = source.indexOf('</Modal>', start);
  assert.ok(start >= 0 && end > start, 'credential modal exists');
  const contents = source.slice(start, end);
  assert.match(contents, /workloadIssueUncertain/);
  assert.match(contents, /workloadIssueReviewed/);
  assert.match(contents, /!listVerified \|\| issueBlocked \|\| busy/);
  assert.match(contents, /issueUncertain && !reviewAcknowledged/);
});
