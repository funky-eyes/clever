import test from 'node:test';
import assert from 'node:assert/strict';
import { wantsRawApiResponse } from '../src/raw-response.ts';

test('only the precise export and A2A invocation routes receive raw response text', () => {
  for (const [path, method] of [
    ['/audit/export?limit=250', 'GET'], ['/export?include_inactive=false', 'GET'],
    ['/export/selective?include_dependencies=true', 'POST'], ['/a2a/agent/invoke', 'POST'],
    ['/a2a/name%2Fencoded/invoke', 'POST'],
    ['/llm/usage', 'GET'], ['/llm/usage?model_id=m', 'GET'],
    ['/llm/quotas/callers/c', 'GET'], ['/llm/quotas/models/m', 'GET'], ['/llm/quotas/targets/p', 'GET'],
    ['/llm/providers/p/accounts', 'GET'], ['/llm/providers/p/accounts/secondary', 'PUT'],
  ]) assert.equal(wantsRawApiResponse(path, method), true, `${method} ${path}`);
  for (const [path, method] of [
    ['/a2a/agent/invoke', 'GET'], ['/a2a/agent/invoke?unexpected=1', 'POST'],
    ['/a2a/agent/sub/invoke', 'POST'], ['/a2a//invoke', 'POST'], ['/a2a/agent/jsonrpc', 'POST'],
    ['/export?x=1', 'POST'], ['/export/selective?x=1', 'GET'], ['/audit/export?x=1', 'POST'],
    ['/llm/usage', 'POST'], ['/llm/usage-extra', 'GET'], ['/llm/quotas/models/m/extra', 'GET'],
    ['/llm/providers/p/accounts/secondary', 'GET'], ['/llm/providers/p/accounts/primary', 'PUT'],
    ['/teams/team/llm/providers/p/accounts', 'GET'], ['/llm/providers/p/accounts/extra', 'PUT'],
  ]) assert.equal(wantsRawApiResponse(path, method), false, `${method} ${path}`);
});
