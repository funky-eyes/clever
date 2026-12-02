import test from 'node:test';
import assert from 'node:assert/strict';
import { clientForAlias, clientSetupCommand } from '../src/llm-client-setup.ts';

const origin = 'https://gateway.example.test:8443';
const alias = 'team-code';

test('setup is available for enabled team aliases with a compatible protocol', () => {
  const chat = { team_id: 'team', enabled: true, capability: 'chat' };
  const anthropic = { adapter: 'anthropic', enabled: true };
  assert.equal(clientForAlias(chat, anthropic), 'claude-code');
  assert.equal(clientForAlias({ ...chat, team_id: null }, anthropic), undefined);
  assert.equal(clientForAlias({ ...chat, enabled: false }, anthropic), undefined);
  assert.equal(clientForAlias(chat, { ...anthropic, enabled: false }), undefined);
  assert.equal(clientForAlias(chat, { ...anthropic, adapter: 'openai' }), undefined);
  assert.equal(clientForAlias(chat), undefined);
  for (const capability of ['responses', 'responses_bridge', 'responses_state']) {
    assert.equal(clientForAlias({ ...chat, capability }), 'codex');
  }
  assert.equal(clientForAlias({ ...chat, capability: 'embeddings' }, anthropic), undefined);
});

test('Claude Code uses the origin and sends the caller token only as bearer auth', () => {
  const command = clientSetupCommand('claude-code', origin, alias, "Paste your team's token");
  assert.ok(command.includes(`export ANTHROPIC_BASE_URL='${origin}'\n`));
  assert.ok(command.includes(`export ANTHROPIC_MODEL='${alias}'\n`));
  assert.ok(command.includes('unset ANTHROPIC_API_KEY ANTHROPIC_CUSTOM_HEADERS'));
  assert.ok(command.includes('export ANTHROPIC_AUTH_TOKEN="$CLEVER_LLM_TOKEN"'));
  assert.ok(command.includes('export ANTHROPIC_DEFAULT_HAIKU_MODEL="$ANTHROPIC_MODEL"'));
  assert.ok(command.includes(`'Paste your team'"'"'s token'`));
  assert.ok(command.endsWith('\n  claude\n)'));
});

test('Codex uses a custom HTTP Responses provider with a token read at launch', () => {
  const command = clientSetupCommand('codex', origin, alias, 'Paste your token');
  assert.ok(command.startsWith('(\n'));
  assert.ok(command.includes('IFS= read -rs CLEVER_LLM_TOKEN || exit'));
  assert.ok(command.includes(`-c 'model="${alias}"'`));
  assert.ok(command.includes(`-c 'model_reasoning_effort="none"'`));
  assert.ok(command.includes(`-c 'model_reasoning_summary="none"'`));
  assert.ok(command.includes(`-c 'web_search="disabled"'`));
  assert.ok(command.includes(`-c 'features.multi_agent=false'`));
  assert.ok(command.includes(`-c 'model_providers.clever.base_url="${origin}/v1"'`));
  assert.ok(command.includes(`-c 'model_providers.clever.env_key="CLEVER_LLM_TOKEN"'`));
  assert.ok(command.includes(`-c 'model_providers.clever.wire_api="responses"'`));
  assert.ok(command.includes(`-c 'model_providers.clever.supports_websockets=false'`));
  assert.ok(command.endsWith('\n)'));
});
