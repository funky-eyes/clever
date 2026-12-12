import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const page = readFileSync(new URL('../src/pages/LlmChatPolicy.tsx', import.meta.url), 'utf8');
const translations = readFileSync(new URL('../src/i18n.ts', import.meta.url), 'utf8');

test('Presidio has its own selector and defaults independently of local rules', () => {
  assert.match(page, /name="input_messages" label=\{t\('llmGuardrailInputWindow'\)\}/);
  assert.match(page, /name=\{\['external', 'input_messages'\]\} label=\{t\('llmPresidioInputWindow'\)\}/);
  assert.match(page, /const defaultExternal = \{[^}]*input_messages: 'all'/s);
  assert.match(page, /input_messages: external\.input_messages \?\? 'all'/);
  assert.match(page, /input_messages: value\.guardrails\?\.input_messages \?\? 'all'/);
  assert.match(page, /Object\.hasOwn\(inputWindows, external\.input_messages\)/);
  assert.match(page, /input_messages: values\.external\.input_messages === 'latest_turn' \? 'latest_turn' : undefined/);
});

test('both languages explain that the Presidio input window does not narrow output', () => {
  for (const key of ['llmPresidioInputWindow', 'llmPresidioInputWindowHelp']) {
    assert.equal(translations.split(key + ':').length - 1, 2);
  }
  assert.match(translations, /llmPresidioInputWindowHelp: "[^"]*output/i);
  assert.match(translations, /llmPresidioInputWindowHelp: "[^"]*输出/);
});
