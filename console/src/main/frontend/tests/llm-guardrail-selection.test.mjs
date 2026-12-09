import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const page = readFileSync(new URL('../src/pages/LlmChatPolicy.tsx', import.meta.url), 'utf8');
const translations = readFileSync(new URL('../src/i18n.ts', import.meta.url), 'utf8');

test('Chat policy exposes independent local and external input selectors', () => {
  assert.match(page, /const inputMessages = \{ all: 'llmGuardrailAllMessages', latest_turn: 'llmGuardrailLatestTurn' \}/);
  assert.match(page, /name="input_messages" label=\{t\('llmGuardrailInputMessages'\)\}/);
  assert.match(page, /name=\{\['external', 'input_messages'\]\} label=\{t\('llmGuardrailInputMessages'\)\}/);
  assert.equal((page.match(/<Select options=\{options\(inputMessages\)\} \/>/g) ?? []).length, 2);
});

test('legacy policy loading defaults both selectors to all and validates supplied values', () => {
  assert.match(page, /input_messages: value\.guardrails\?\.input_messages \?\? 'all'/);
  assert.match(page, /input_messages: external\.input_messages \?\? 'all'/);
  assert.match(page, /value\.guardrails\.input_messages === undefined \|\| Object\.hasOwn\(inputMessages, value\.guardrails\.input_messages\)/);
  assert.match(page, /external\.input_messages !== undefined && !Object\.hasOwn\(inputMessages, external\.input_messages\)/);
  assert.match(page, /const defaultExternal = \{[^}]*input_messages: 'all'/s);
});

test('save serializes the local choice and preserves the separate external choice', () => {
  assert.match(page, /guardrails:.*\{ mode: values\.mode, input_messages: values\.input_messages, rules \}/);
  assert.match(page, /const external = !values\.externalEnabled \? null : \{\s*\.\.\.values\.external,/);
  assert.match(page, /external_guardrails: headroomOnly \? null : external/);
  assert.match(page, /await api\(path, \{ method: 'PUT', signal: controller\.signal, body: JSON\.stringify\(payload\) \}\)/);
});

test('input-selection labels and help are available in both console languages', () => {
  for (const key of ['llmGuardrailInputMessages', 'llmGuardrailAllMessages', 'llmGuardrailLatestTurn', 'llmGuardrailInputMessagesHelp']) {
    assert.equal((translations.match(new RegExp(`^\\s*${key}:`, 'gm')) ?? []).length, 2, key);
  }
});
