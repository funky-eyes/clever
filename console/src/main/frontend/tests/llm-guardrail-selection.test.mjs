import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { translate } from '../src/i18n.ts';
import { changeInspector, inspectorFields, inspectorPayload, validInspector } from '../src/llm-external-guardrails.ts';

const page = readFileSync(new URL('../src/pages/LlmChatPolicy.tsx', import.meta.url), 'utf8');
const translations = readFileSync(new URL('../src/i18n.ts', import.meta.url), 'utf8');
const common = { mode: 'enforce', timeout_ms: 500, has_credential: true };
const presidio = { ...common, endpoint: 'https://api.openai.com/v1/moderations', direction: 'both',
  action: 'redact', language: 'en', entities: ['EMAIL_ADDRESS'] };
const moderation = { ...common, backend: 'openai_moderation', direction: 'input', action: 'block' };

test('Chat policy lets operators opt into a fixed OpenAI input inspector with its own egress notice', () => {
  assert.ok(page.includes("name={['external', 'backend']}"), 'missing inspection service selector');
  assert.ok(page.includes("name={['external', 'fail_open']}"), 'missing fail-open control');
  for (const locale of ['en-US', 'zh-CN']) {
    assert.equal(translate(locale, 'llmModerationBackend'), 'OpenAI Moderation');
    assert.match(translate(locale, 'llmModerationInputWindowHelp'), /api\.openai\.com/);
    assert.match(translate(locale, 'llmModerationInputWindowHelp'), /omni-moderation-latest/);
  }
});

test('Presidio has its own selector and defaults independently of local rules', () => {
  assert.match(page, /name="input_messages" label=\{t\('llmGuardrailInputWindow'\)\}/);
  assert.ok(page.includes("name={['external', 'input_messages']}"));
  assert.ok(page.includes("moderationEnabled ? 'llmModerationInputWindow' : 'llmPresidioInputWindow'"));
  assert.match(page, /input_messages: value\.guardrails\?\.input_messages \?\? 'all'/);
  assert.equal(inspectorFields().input_messages, 'all');
  assert.equal(inspectorFields().backend, 'presidio');
  for (const view of [presidio, moderation]) {
    assert.equal(inspectorFields(view).input_messages, 'all');
    const all = inspectorPayload(inspectorFields(view), view, 'keep');
    assert.ok(!Object.hasOwn(all, 'input_messages'));
    const latest = { ...view, input_messages: 'latest_turn' };
    assert.equal(validInspector(latest), true);
    assert.equal(inspectorPayload(inspectorFields(latest), latest, 'keep').input_messages, 'latest_turn');
    for (const bad of [null, 'previous', ['all'], false, '__proto__']) {
      assert.equal(validInspector({ ...view, input_messages: bad }), false);
      assert.equal(inspectorPayload({ ...inspectorFields(view), input_messages: bad }, view, 'keep'), 'llmInvalidResponse');
    }
  }
});

test('both languages explain that the Presidio input window does not narrow output', () => {
  for (const key of ['llmPresidioInputWindow', 'llmPresidioInputWindowHelp']) {
    assert.equal(translations.split(key + ':').length - 1, 2);
  }
  assert.match(translations, /llmPresidioInputWindowHelp: "[^"]*output/i);
  assert.match(translations, /llmPresidioInputWindowHelp: "[^"]*输出/);
});

test('Moderation accepts only a fixed input blocker with bounded timeouts and a stored credential', () => {
  for (const mode of ['enforce', 'monitor']) {
    for (const timeout_ms of [50, 2000]) {
      assert.equal(validInspector({ ...moderation, mode, timeout_ms }), true);
    }
  }
  for (const invalid of [{ backend: 'unknown' }, { mode: 'other' }, { timeout_ms: 49 }, { timeout_ms: 2001 },
    { timeout_ms: 100.5 }, { fail_open: 'false' }, { fail_open: null }, { action: 'redact' },
    { direction: 'output' }, { has_credential: false }, { endpoint: presidio.endpoint },
    { model: 'custom' }, { credential: 'secret' }, { language: 'en' }, { entities: [] }]) {
    assert.equal(validInspector({ ...moderation, ...invalid }), false);
  }
  assert.equal(validInspector(presidio), true);
  assert.equal(validInspector({ ...presidio, backend: 'openai_moderation' }), false);
  assert.equal(validInspector({ ...presidio, entities: ['EMAIL_ADDRESS', 'EMAIL_ADDRESS'] }), false);
});

test('a backend switch drops typed secrets and never inherits a stored key even for identical URLs', () => {
  const toModeration = changeInspector('openai_moderation', presidio);
  const toPresidio = changeInspector('presidio', moderation);
  for (const change of [toModeration, toPresidio]) {
    assert.equal({ inspectorCredential: 'pending-secret', ...change }.inspectorCredential, undefined);
    assert.equal(change.external.fail_open, false);
  }
  assert.equal(toModeration.inspectorCredentialMode, 'replace');
  assert.equal(toPresidio.inspectorCredentialMode, 'clear');
  const fields = { ...inspectorFields(presidio), ...toModeration.external, input_messages: 'latest_turn' };
  for (const operation of ['keep', 'clear']) {
    assert.equal(inspectorPayload(fields, presidio, operation), 'llmModerationRequiresCredential');
  }
  assert.equal(inspectorPayload(fields, undefined, 'keep'), 'llmModerationRequiresCredential');
  assert.equal(typeof inspectorPayload(fields, presidio, 'replace', ' '), 'string');
  assert.deepEqual(inspectorPayload(fields, presidio, 'replace', 'new-key'), {
    backend: 'openai_moderation', mode: 'enforce', timeout_ms: 500, direction: 'input', action: 'block',
    input_messages: 'latest_turn', credential: 'new-key', fail_open: false,
  });
  const pres = inspectorFields(presidio);
  assert.equal(inspectorPayload(pres, moderation, 'keep'), 'llmExternalEndpointCredential');
  assert.equal(inspectorPayload({ ...pres, endpoint: 'https://new.example/analyze' }, presidio, 'keep'),
    'llmExternalEndpointCredential');
  const { has_credential, ...legacy } = presidio;
  assert.deepEqual(inspectorPayload(pres, moderation, 'clear'), { ...legacy, credential: null });
  assert.deepEqual(inspectorPayload(pres, presidio, 'keep', 'ignored'), legacy);
});

test('same-service Moderation updates may retain the secret and opt into fail-open explicitly', () => {
  assert.equal(changeInspector('openai_moderation', moderation).inspectorCredentialMode, 'keep');
  assert.equal(inspectorFields(moderation).fail_open, false);
  const view = { ...moderation, input_messages: 'latest_turn', fail_open: true };
  const { has_credential, ...expected } = view;
  assert.deepEqual(inspectorPayload(inspectorFields(view), view, 'keep', 'ignored'), expected);
  assert.equal(inspectorPayload(inspectorFields(view), view, 'clear'), 'llmModerationRequiresCredential');
});

test('Lakera sends only its own input policy and never borrows another backend credential', () => {
  const lakera = { ...moderation, backend: 'lakera', fail_open: true, input_messages: 'latest_turn' };
  assert.equal(validInspector(lakera), true);
  for (const bad of [{ direction: 'output' }, { action: 'redact' }, { project_id: 'other' },
    { endpoint: 'https://example.invalid' }, { has_credential: false }, { fail_open: 'true' }]) {
    assert.equal(validInspector({ ...lakera, ...bad }), false);
  }
  const fields = inspectorFields(lakera);
  assert.equal(fields.backend, 'lakera');
  assert.deepEqual(inspectorPayload(fields, lakera, 'keep'), {
    backend: 'lakera', mode: 'enforce', direction: 'input', action: 'block', timeout_ms: 500,
    fail_open: true, input_messages: 'latest_turn',
  });
  for (const source of [moderation, presidio, undefined]) {
    const changed = changeInspector('lakera', source);
    assert.equal(changed.inspectorCredentialMode, 'replace');
    assert.equal(changed.inspectorCredential, undefined);
    assert.equal(changed.external.fail_open, false);
    assert.equal(inspectorPayload(fields, source, 'keep'), 'llmLakeraRequiresCredential');
    assert.equal(inspectorPayload(fields, source, 'clear'), 'llmLakeraRequiresCredential');
    assert.deepEqual(inspectorPayload(fields, source, 'replace', 'fresh'), {
      ...inspectorPayload(fields, lakera, 'keep'), credential: 'fresh',
    });
  }
  assert.equal(changeInspector('openai_moderation', lakera).inspectorCredentialMode, 'replace');
  assert.equal(inspectorPayload(inspectorFields(moderation), lakera, 'keep'), 'llmModerationRequiresCredential');
  for (const locale of ['en-US', 'zh-CN']) {
    assert.equal(translate(locale, 'llmLakeraBackend'), 'Lakera Guard');
    assert.match(translate(locale, 'llmLakeraInputWindowHelp'), /api\.lakera\.ai/);
    assert.match(translate(locale, 'llmLakeraInputWindowHelp'), /flagged/);
  }
  assert.match(page, /llmLakeraInputWindowHelp/);
  assert.match(page, /llmLakeraFailOpen/);
});

test('Lakera output checks never inherit the input failure switch or the previous service direction', () => {
  const both = { ...moderation, backend: 'lakera', direction: 'both', fail_open: true, output_fail_open: false };
  const output = { ...moderation, backend: 'lakera', direction: 'output', output_fail_open: true };
  for (const view of [both, output]) {
    assert.equal(validInspector(view), true);
    const { has_credential, ...wire } = view;
    assert.deepEqual(inspectorPayload(inspectorFields(view), view, 'keep'), wire);
  }
  assert.equal(inspectorFields(both).output_fail_open, false);
  for (const bad of [{ ...both, output_fail_open: 1 }, { ...output, fail_open: true },
    { ...output, input_messages: 'latest_turn' }, { ...moderation, output_fail_open: false },
    { ...presidio, output_fail_open: true }, { ...both, direction: 'input' }, { ...both, direction: 'other' }]) {
    assert.equal(validInspector(bad), false);
  }
  const changed = changeInspector('lakera', presidio);
  assert.equal(changed.external.direction, 'input');
  assert.equal(changed.external.output_fail_open, false);
  const fields = { ...inspectorFields(both), input_messages: 'latest_turn', direction: 'output' };
  assert.deepEqual(inspectorPayload(fields, both, 'keep'), {
    backend: 'lakera', direction: 'output', action: 'block', mode: 'enforce', timeout_ms: 500, output_fail_open: false,
  });
  assert.equal(inspectorPayload({ ...fields, direction: 'other' }, both, 'keep'), 'llmInvalidResponse');
  assert.equal(inspectorPayload({ ...fields, output_fail_open: 'true' }, both, 'keep'), 'llmInvalidResponse');
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmLakeraOutputHelp'), /assistant/);
    assert.match(translate(locale, 'llmLakeraOutputFailOpen'), /Lakera/);
  }
});

test('Lakera project changes never reuse a credential from another project or backend', () => {
  const stored = { ...moderation, backend: 'lakera', project_id: 'project-West_42', fail_open: false };
  assert.equal(validInspector(stored), true);
  const fields = inspectorFields(stored);
  assert.equal(fields.project_id, stored.project_id);
  const { has_credential, ...wire } = stored;
  assert.deepEqual(inspectorPayload(fields, stored, 'keep'), wire);
  assert.equal(changeInspector('lakera', stored).external.project_id, stored.project_id);
  assert.equal(changeInspector('presidio', stored).external.project_id, '');
  for (const project_id of ['project-west_42', '', 'project-' + 'x'.repeat(120)]) {
    const next = { ...fields, project_id };
    assert.equal(inspectorPayload(next, stored, 'keep'), 'llmLakeraProjectCredential');
    const saved = inspectorPayload(next, stored, 'replace', 'replacement');
    assert.equal(saved.credential, 'replacement');
    assert.equal(saved.project_id, project_id || undefined);
    assert.equal('project_id' in saved, Boolean(project_id));
  }
  for (const project_id of [' project-x', 'project-x\n', 'project-', 'project-ü', 'project-../a',
    'project-' + 'X'.repeat(121), 1, null, ['project-Abc']]) {
    assert.equal(validInspector({ ...stored, project_id }), false);
    assert.equal(inspectorPayload({ ...fields, project_id }, stored, 'replace', 'ignored'), 'llmLakeraProjectInvalid');
  }
  assert.equal(validInspector({ ...stored, project_id: '' }), false);
  for (const view of [presidio, moderation]) {
    assert.equal(validInspector({ ...view, project_id: stored.project_id }), false);
    const other = { ...inspectorFields(view), project_id: stored.project_id };
    assert.equal('project_id' in inspectorPayload(other, view, 'keep'), false);
  }
  const legacy = { ...moderation, backend: 'lakera' };
  assert.equal(inspectorPayload(fields, legacy, 'keep'), 'llmLakeraProjectCredential');
  assert.ok(page.includes("name={['external', 'project_id']}"));
  for (const locale of ['en-US', 'zh-CN']) {
    assert.match(translate(locale, 'llmLakeraProjectHelp'), /project-/);
    assert.match(translate(locale, 'llmLakeraProjectCredential'), /Lakera/);
  }
});
