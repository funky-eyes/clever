import test from 'node:test';
import assert from 'node:assert/strict';
import { ApiHttpError, isApiHttpErrorStatus } from '../src/api-error.ts';

test('status-aware API errors distinguish role conflicts from authorization revocation', () => {
  const conflict = new ApiHttpError(409, 'Team role has changed; refresh before updating');
  const denied = new ApiHttpError(403, 'Missing permission for team scope');
  assert.equal(conflict.name, 'ApiHttpError');
  assert.equal(conflict.message, 'Team role has changed; refresh before updating');
  assert.equal(conflict.status, 409);
  assert.equal(isApiHttpErrorStatus(conflict, 409), true);
  assert.equal(isApiHttpErrorStatus(conflict, 403), false);
  assert.equal(isApiHttpErrorStatus(denied, 403), true);
  assert.equal(isApiHttpErrorStatus(denied, 409), false);
  assert.equal(isApiHttpErrorStatus(new Error('409'), 409), false);
  assert.equal(isApiHttpErrorStatus({ status: 409, message: 'forged' }, 409), false);
  assert.equal(isApiHttpErrorStatus(null, 409), false);
});
