// Browser half of smoke_llm_console.py. Credentials travel over the parent's private pipes.
import { createRequire } from 'node:module';
import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.CLEVER_PLAYWRIGHT_MODULE || 'playwright');
const input = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({
  headless: true,
  executablePath: process.env.CLEVER_CHROMIUM_EXECUTABLE || undefined,
  args: process.env.CLEVER_CHROMIUM_EXECUTABLE ? ['--no-sandbox', '--disable-dev-shm-usage'] : [],
});
try {
  const page = await browser.newPage({ locale: 'en-US' });
  page.setDefaultTimeout(10000);
  await page.goto(input.base + '/console/');
  const button = (name) => page.getByRole('button', { name, exact: true });
  const tab = (name) => page.getByRole('tab', { name, exact: true }).click();
  const dialog = page.getByRole('dialog');
  const ok = () => dialog.getByRole('button', { name: 'OK', exact: true }).click();
  async function select(control, label) {
    await control.click();
    await page
      .locator('.ant-select-dropdown:visible .ant-select-item-option')
      .filter({ hasText: label })
      .first()
      .click();
  }
  async function selectRouting(control, label, multiple = false) {
    // Make room for the menu before opening it. Scrolling a portaled option can move its trigger.
    await control.scrollIntoViewIfNeeded();
    await control.evaluate(el => el.scrollIntoView({ block: 'start', inline: 'nearest', behavior: 'instant' }));
    await control.click();
    // A closing popup can still be visible when the same routing control reopens.
    const expanded = control.and(page.locator('[aria-expanded="true"][aria-controls]'));
    const list = await expanded.getAttribute('aria-controls');
    const id = await control.getAttribute('id');
    const popup = page.locator('.ant-select-dropdown').filter({ has: page.locator(`[id="${list}"]`) });
    // Filter the virtual status list to one physical row before clicking.
    if (multiple) await control.fill(label);
    const options = popup.locator(multiple ? '.ant-select-item-option:only-child' : '.ant-select-item-option');
    await options.filter({ has: page.getByText(label, { exact: true }) }).click();
    const host = dialog.locator('.ant-select').filter({ has: page.locator(`input[id="${id}"]`) });
    const selected = multiple ? host.locator('.ant-select-selection-item').filter({ hasText: label }) : host;
    await selected.waitFor();
    if (multiple) await control.press('Escape');
    await popup.waitFor({ state: 'hidden' });
    await control.and(page.locator('[aria-expanded="false"]')).waitFor();
    assert.equal((await selected.innerText()).trim(), label);
  }
  async function verifyConditionalQuota() {
    const name = 'Acceptance window';
    const policy = page.getByRole('row').filter({ hasText: name });
    const field = (label) => dialog.getByLabel(label, { exact: true });
    // The underlying tab also has a Save quotas action. Match the visible text inside this dialog.
    const save = dialog.getByRole('button').filter({ hasText: /^Save quotas$/ });
    const collection = '/teams/' + input.team + '/llm/quota-policies';
    const write = (method, path) => page.waitForResponse((r) =>
      r.request().method() === method && new URL(r.url()).pathname.endsWith(path));
    await button('Add policy').click();
    await field('Name').fill(name);
    await field('Maximum requests').fill('20');
    await select(field('Window type'), 'Sliding');
    await dialog.getByRole('button', { name: 'Add group', exact: true }).click();
    await select(field('Group logic'), 'Any (OR)');
    await select(field('Operator'), '~*');
    await field('Value').fill('^chat$');
    const groups = field('Count separately by');
    await groups.fill('caller_tag:region');
    await groups.press('Enter');
    await groups.press('Escape');
    const [response] = await Promise.all([write('POST', collection), save.click()]);
    assert.equal(response.status(), 201);
    const body = await response.json();
    assert.equal(body.window_type, 'sliding');
    assert.equal(body.max_requests, 20);
    assert.deepEqual(body.group_by, ['team', 'caller_tag:region']);
    assert.deepEqual(body.conditions, [
      { logic: 'or', children: [{ dimension: 'model_name', operator: '~*', value: '^chat$' }] },
    ]);
    const item = collection + '/' + body.id;
    await dialog.waitFor({ state: 'hidden' });
    await policy.getByRole('button', { name: 'Edit', exact: true }).click();
    await dialog.getByText('Sliding', { exact: true }).waitFor();
    await dialog.getByText('Any (OR)', { exact: true }).waitFor();
    assert.equal(await field('Value').inputValue(), '^chat$');
    await field('Maximum requests').fill('21');
    const [update] = await Promise.all([write('PUT', item), save.click()]);
    assert.equal(update.status(), 200);
    const revision = await update.json();
    assert.equal(revision.max_requests, 21);
    assert.deepEqual(revision.conditions, body.conditions);
    assert.deepEqual(revision.group_by, body.group_by);
    assert.equal(revision.window_type, 'sliding');
    assert.equal(revision.version, body.version + 1);
    await dialog.waitFor({ state: 'hidden' });
    await policy.filter({ hasText: '21' }).getByRole('button', { name: 'Edit', exact: true }).click();
    const combine = dialog.getByRole('switch', { name: 'Combine multiple limits', exact: true });
    await combine.click();
    await field('Requests per second').waitFor();
    await save.click();
    await dialog.getByText('Check the match conditions, grouping dimensions, limits and suspension periods.').waitFor();
    const limits = [
      ['Requests per second', '1'],
      ['Requests per minute', '20'],
      ['Requests per hour', '0'],
      ['Requests per day', '500'],
      ['Tokens per minute', '700'],
      ['Tokens per day', '9007199254740993'],
      ['Concurrent attempts', '3'],
    ];
    for (const [label, value] of limits) await field(label).fill(value);
    await dialog.getByText('Each admitted attempt', { exact: true }).waitFor();
    await select(field('Count requests by'), 'Once across retries');
    await dialog.getByText(/Direct limits still apply to each attempt/).waitFor();
    await dialog.getByText('At admission', { exact: true }).waitFor();
    await select(field('Token charge time'), 'At completion');
    await dialog.getByText(/Missing usage counts as zero/).waitFor();
    await select(field('Window type'), 'Sliding');
    const [combined] = await Promise.all([write('PUT', item), save.click()]);
    assert.equal(combined.status(), 200);
    const raw = await combined.text();
    assert.match(raw, /"tpd":9007199254740993\b/);
    const result = JSON.parse(raw);
    assert.equal(result.version, revision.version + 1);
    assert.ok(!Object.hasOwn(result, 'window') && !Object.hasOwn(result, 'max_requests'));
    assert.deepEqual(result.conditions, body.conditions);
    assert.deepEqual(result.group_by, body.group_by);
    assert.equal(result.limits.window_type, 'sliding');
    assert.equal(result.limits.token_accounting, 'completion');
    assert.equal(result.limits.request_accounting, 'request');
    assert.equal(result.limits.rph, 0);
    assert.equal(result.limits.concurrency, 3);
    await dialog.waitFor({ state: 'hidden' });
    await policy.filter({ hasText: 'Requests per hour' }).getByRole('button', { name: 'Edit', exact: true }).click();
    await field('Requests per second').waitFor();
    assert.equal(await combine.getAttribute('aria-checked'), 'true');
    await dialog.getByText('At completion', { exact: true }).waitFor();
    await dialog.getByText('Once across retries', { exact: true }).waitFor();
    await select(field('Count requests by'), 'Once per Headroom turn');
    const [turn] = await Promise.all([write('PUT', item), save.click()]);
    assert.equal(turn.status(), 200);
    const turnPolicy = await turn.json();
    assert.equal(turnPolicy.version, result.version + 1);
    assert.equal(turnPolicy.limits.request_accounting, 'ccr_turn');
    assert.equal(turnPolicy.limits.token_accounting, 'completion');
    await dialog.waitFor({ state: 'hidden' });
    await policy.filter({ hasText: 'Once per Headroom turn' }).getByRole('button', { name: 'Edit', exact: true }).click();
    await dialog.getByText('Once per Headroom turn', { exact: true }).waitFor();
    const requestLimits = limits.filter(([label]) => label.startsWith('Requests per '));
    for (const [label] of requestLimits) await field(label).clear();
    await field('Count requests by').waitFor({ state: 'hidden' });
    await field('Token charge time').waitFor();
    for (const [label, value] of requestLimits) await field(label).fill(value);
    await field('Count requests by').waitFor();
    await select(field('Count requests by'), 'Each admitted attempt');
    for (const [label, value] of limits) assert.equal(await field(label).inputValue(), value);
    await field('Tokens per minute').clear();
    await field('Token charge time').waitFor();
    await field('Tokens per day').clear();
    await field('Token charge time').waitFor({ state: 'hidden' });
    const [requestsOnly] = await Promise.all([write('PUT', item), save.click()]);
    assert.equal(requestsOnly.status(), 200);
    const noTokens = await requestsOnly.json();
    assert.equal(noTokens.version, turnPolicy.version + 1);
    assert.equal(noTokens.limits.rph, 0);
    assert.ok(!Object.hasOwn(noTokens.limits, 'request_accounting'));
    for (const key of ['tpd', 'tpm', 'token_accounting']) assert.ok(!Object.hasOwn(noTokens.limits, key));
    await dialog.waitFor({ state: 'hidden' });
    await policy.filter({ hasText: 'Requests per hour' }).getByRole('button', { name: 'Edit', exact: true }).click();
    await field('Requests per second').waitFor();
    assert.equal(await field('Tokens per day').inputValue(), '');
    await combine.click();
    await field('Maximum requests').fill('23');
    const [restored] = await Promise.all([write('PUT', item), save.click()]);
    assert.equal(restored.status(), 200);
    const single = await restored.json();
    assert.equal(single.version, noTokens.version + 1);
    assert.equal(single.max_requests, 23);
    assert.ok(!Object.hasOwn(single, 'limits'));
    assert.deepEqual(single.conditions, body.conditions);
    await dialog.waitFor({ state: 'hidden' });
    await policy.filter({ hasText: '23' }).getByRole('button', { name: 'Delete', exact: true }).click();
    const [deleted] = await Promise.all([write('DELETE', item), button('OK').click()]);
    assert.equal(deleted.status(), 204);
    await policy.waitFor({ state: 'hidden' });
  }
  await page.getByLabel('Username / email').fill(input.username);
  await page.getByLabel('Password', { exact: true }).fill(input.password);
  await button('Sign in').click();
  await page.getByRole('menuitem', { name: 'LLM gateway' }).click();
  // An actor with only one visible team should land on its management tabs directly.
  await page.getByRole('tab', { name: 'Providers', exact: true }).waitFor();
  const responsesCapability = input.phase.startsWith('responses-stateful-')
    ? 'Stateful Responses API'
    : 'Responses API via Chat adapter';
  if (['responses-bridge-create', 'responses-stateful-create'].includes(input.phase)) {
    await tab('Model aliases');
    for (const model of input.models) {
      await button('Add model alias').click();
      await dialog.getByLabel('Name', { exact: true }).fill(model.name);
      // Both Responses options are near the end of the virtual list. Wrap from the default Chat option.
      const capability = dialog.getByLabel('Capability', { exact: true });
      await capability.click();
      const dropdown = page.locator('.ant-select-dropdown:visible');
      await dropdown.locator('.ant-select-item-option-selected').waitFor();
      await page.mouse.move(0, 0);
      const active = dropdown.locator('.ant-select-item-option-active');
      for (let step = 0; step < 8 && (await active.innerText()) !== responsesCapability; step++) {
        await capability.press('ArrowUp');
      }
      assert.equal(await active.innerText(), responsesCapability);
      await capability.press('Enter');
      await select(dialog.getByLabel('Provider', { exact: true }), model.provider);
      await dialog.getByLabel('Provider model ID').fill(model.upstream);
      const saved = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/llm/models'));
      await ok();
      assert.equal((await saved).status(), 201);
      await page.getByRole('row').filter({ hasText: model.name }).getByText(responsesCapability).waitFor();
    }
  } else if (['responses-bridge-read', 'responses-stateful-read'].includes(input.phase)) {
    await tab('Model aliases');
    for (const model of input.models) {
      const row = page.getByRole('row').filter({ hasText: model.name });
      await row.getByText(responsesCapability).waitFor();
      await row.getByText(model.provider).waitFor();
    }
  } else if (input.phase === 'platform') {
    await page.getByRole('tab', { name: 'Platform catalog', exact: true }).waitFor();
    await button('Add provider').click();
    await dialog.getByLabel('Name', { exact: true }).fill('Shared upstream');
    await dialog.getByLabel('Provider API base URL').fill(input.provider);
    await dialog.getByLabel('New provider key').fill(input.key);
    await ok();
    await page.getByRole('row').filter({ hasText: 'Shared upstream' }).waitFor();
    await tab('Model aliases');
    await button('Add model alias').click();
    await dialog.getByLabel('Name', { exact: true }).fill('shared-chat');
    await select(dialog.getByLabel('Provider', { exact: true }), 'Shared upstream');
    await dialog.getByLabel('Provider model ID').fill('vendor-native');
    await ok();
    await button('Manage team access').waitFor();
    await tab('Quotas');
    await select(page.getByRole('combobox', { name: 'Model alias' }), 'shared-chat');
    await page.getByLabel('Tokens per UTC day').fill('1000');
    const saved = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('/llm/quotas/models/'));
    await button('Save quotas').click();
    assert.equal((await saved).status(), 200);
    await tab('Caller tokens');
    await button('Create token').click();
    await dialog.getByLabel('Name', { exact: true }).fill('platform-caller');
    await select(dialog.getByLabel('Granted models'), 'shared-chat');
    await dialog.getByLabel('Name', { exact: true }).click();
    await ok();
    const issued = page.getByRole('alert').filter({ hasText: 'Copy this token now' });
    const token = (await issued.locator('code').innerText()).trim();
    assert.ok(token.length > 32);
    await page.reload();
    await page.getByRole('menuitem', { name: 'LLM gateway', exact: true }).click();
    await page.getByRole('tab', { name: 'Platform catalog', exact: true }).waitFor();
    assert.equal(await page.getByText('Authenticate to manage MCP services.', { exact: false }).count(), 0);
    process.stdout.write(JSON.stringify({ token }));
  } else if (input.phase === 'platform-usage') {
    await tab('Usage');
    await page.getByText('Upstream attempts', { exact: true }).waitFor();
    const requests = page.getByText('Requests', { exact: true });
    const value = await requests.evaluate((el) =>
      el.closest('th')?.nextElementSibling?.textContent ??
      el.closest('.ant-descriptions-item')?.querySelector('.ant-descriptions-item-content')?.textContent,
    );
    assert.equal(value?.trim(), '1');
  } else if (input.phase === 'platform-pagination') {
    let template;
    await page.route('**/llm/models**', async (route) => {
      const url = new URL(route.request().url());
      if (url.searchParams.has('after')) {
        assert.ok(template);
        await route.fulfill({ json: { items: [{ ...template, id: 'ffffffff-ffff-ffff-ffff-ffffffffffff', name: 'second-page-model' }] } });
      } else {
        const response = await route.fetch();
        const body = await response.json();
        assert.equal(body.items.length, 1);
        template = body.items[0];
        await route.fulfill({ response, json: { ...body, next: template.id } });
      }
    });
    await button('Refresh view').click();
    await tab('Caller tokens');
    await button('Load more model aliases').click();
    await button('Create token').click();
    await select(dialog.getByLabel('Granted models'), 'second-page-model');
    await dialog.getByLabel('Name', { exact: true }).click();
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
    let providerTemplate;
    await page.route('**/llm/providers**', async (route) => {
      const url = new URL(route.request().url());
      if (url.searchParams.has('after')) {
        assert.ok(providerTemplate);
        await route.fulfill({ json: { items: [{ ...providerTemplate, id: 'ffffffff-ffff-ffff-ffff-ffffffffffff', name: 'second-page-provider' }], can_manage: true } });
      } else {
        const response = await route.fetch();
        const body = await response.json();
        assert.equal(body.items.length, 1);
        providerTemplate = body.items[0];
        await route.fulfill({ response, json: { ...body, next: providerTemplate.id } });
      }
    });
    await button('Refresh view').first().click();
    await button('Load more providers').click();
    await tab('Model aliases');
    await button('Add model alias').click();
    await select(dialog.getByLabel('Provider', { exact: true }), 'second-page-provider');
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
  } else if (input.phase === 'platform-grant') {
    await tab('Model aliases');
    await button('Manage team access').click();
    const grantsDialog = page.getByRole('dialog', { name: /^Manage team access/ });
    const picker = grantsDialog.getByRole('combobox', { name: 'Team', exact: true });
    for (const name of input.teams) {
      await picker.click();
      await grantsDialog.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: name }).click();
      const granted = page.waitForResponse((r) => r.request().method() === 'PUT' && /\/llm\/models\/[^/]+\/teams\/[^/]+$/.test(r.url()));
      // Ant Design can keep the loading icon's accessible name during the button transition.
      await grantsDialog.getByRole('button', { name: /Grant access$/ }).click();
      assert.equal((await granted).status(), 204);
      await grantsDialog.getByRole('row').filter({ hasText: name }).waitFor();
    }
    const row = grantsDialog.getByRole('row').filter({ hasText: input.teams[0] });
    await row.getByRole('button', { name: 'Revoke access', exact: true }).click();
    await button('OK').click();
    await row.waitFor({ state: 'hidden' });
    await grantsDialog.getByRole('row').filter({ hasText: input.teams[1] }).waitFor();
  } else if (input.phase === 'foreign') {
    await button('Open by team ID').click();
    await dialog.getByLabel('Team ID', { exact: true }).fill(input.team);
    await dialog.getByRole('button', { name: 'Open team', exact: true }).click();
    await page.getByRole('alert').filter({ hasText: 'Team permission required' }).waitFor();
    assert.equal(await button('Add provider').count(), 0);
  } else if (input.phase === 'reader') {
    await page.getByRole('row').filter({ hasText: 'Primary' }).waitFor();
    assert.equal(await button('Add provider').count(), 0);
    assert.equal(await button('Edit').count(), 0);
  } else if (input.phase === 'configure') {
    await button('Add provider').click();
    await dialog.getByLabel('Name', { exact: true }).fill('Primary');
    await dialog.getByLabel('Provider API base URL').fill(input.provider);
    await dialog.getByLabel('New provider key').fill(input.oldKey);
    await ok();
    await dialog.waitFor({ state: 'hidden' });
    let row = page.getByRole('row').filter({ hasText: 'Primary' });
    await row.getByText('Configured', { exact: true }).waitFor();
    await row.getByRole('button', { name: 'Edit' }).click();
    await select(dialog.getByLabel('Provider credential'), 'Set a new credential');
    await dialog.getByLabel('New provider key').fill(input.newKey);
    await ok();
    await dialog.waitFor({ state: 'hidden' });
    await tab('Model aliases');
    await button('Add model alias').click();
    await dialog.getByLabel('Name', { exact: true }).fill('chat');
    await select(dialog.getByLabel('Provider', { exact: true }), 'Primary');
    await dialog.getByLabel('Provider model ID').fill('vendor-native');
    await ok();
    await dialog.waitFor({ state: 'hidden' });
    const modelRow = page.getByRole('row').filter({ hasText: 'vendor-native' });
    await modelRow.getByRole('button', { name: 'Routing policy' }).click();
    await dialog.getByRole('button', { name: 'Add fallback target' }).click();
    await select(dialog.getByLabel('Provider', { exact: true }), 'Standby');
    await dialog.getByLabel('Provider model ID').fill('standby-native');
    const routingStrategy = dialog.getByLabel('Routing strategy', { exact: true });
    await selectRouting(routingStrategy, 'Lowest cost');
    await dialog.getByText('Uses current model prices in a common currency.', { exact: true }).waitFor();
    await selectRouting(routingStrategy, 'Lowest latency');
    await dialog.getByText('Uses recent successful calls for this team and model alias.', { exact: true }).waitFor();
    await selectRouting(routingStrategy, 'Lowest load');
    await dialog.getByText('Uses in-flight attempts from all replicas, adjusted by target weight.', { exact: true }).waitFor();
    await dialog.getByRole('spinbutton', { name: /Primary target weight/ }).fill('2');
    const maxFallbacks = dialog.getByRole('spinbutton', { name: /Maximum fallback targets/ });
    const retries = dialog.getByRole('spinbutton', { name: /Retries per target/ });
    const delay = dialog.getByRole('spinbutton', { name: /Retry delay/ });
    const maxRetryAfter = dialog.getByRole('spinbutton', { name: /Maximum Retry-After/ });
    assert.equal(await maxFallbacks.inputValue(), '2');
    assert.equal(await retries.inputValue(), '0');
    assert.equal(await delay.inputValue(), '0');
    assert.equal(await maxRetryAfter.inputValue(), '0');
    await maxFallbacks.fill('1');
    await retries.fill('2');
    await delay.fill('125');
    const backoff = dialog.getByLabel('Same-target wait', { exact: true });
    await select(backoff, 'Exponential with jitter');
    await maxRetryAfter.fill('1500');
    await selectRouting(dialog.getByLabel('Retryable upstream statuses'), '503', true);
    await dialog.getByText('Retry policy', { exact: true }).click();
    const healthSwitch = dialog.getByRole('switch', { name: 'Enable target health checks' });
    const threshold = dialog.getByRole('spinbutton', { name: /Consecutive failures/ });
    const cooldown = dialog.getByRole('spinbutton', { name: /Cooldown duration/ });
    assert.equal(await healthSwitch.getAttribute('aria-checked'), 'false');
    await healthSwitch.click();
    await threshold.fill('2');
    await cooldown.fill('1200');
    const customTriggers = dialog.getByRole('switch', { name: 'Choose cooldown status codes', exact: true });
    const countTimeouts = dialog.getByRole('switch', { name: 'Count provider timeouts', exact: true });
    const countTransport = dialog.getByRole('switch', { name: 'Count transport failures', exact: true });
    const cooldownHint = dialog.getByRole('spinbutton', { name: /Cooldown Retry-After limit/ });
    assert.equal(await customTriggers.getAttribute('aria-checked'), 'false');
    assert.equal(await countTimeouts.getAttribute('aria-checked'), 'true');
    assert.equal(await countTransport.getAttribute('aria-checked'), 'true');
    assert.equal(await cooldownHint.inputValue(), '0');
    await customTriggers.click();
    const codes = dialog.getByLabel('Cooldown HTTP statuses', { exact: true });
    await selectRouting(codes, '401', true);
    await countTimeouts.click();
    await countTransport.click();
    await cooldownHint.fill('120000');
    const savedTargets = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith('/fallbacks'));
    await ok();
    const savedRouting = await savedTargets;
    assert.equal(savedRouting.status(), 200);
    const routing = savedRouting.request().postDataJSON();
    assert.equal(routing.strategy, 'least_busy');
    assert.deepEqual(routing.health_policy.trigger_statuses, [401]);
    await dialog.waitFor({ state: 'hidden' });
    await page.reload();
    await page.getByRole('menuitem', { name: 'LLM gateway', exact: true }).click();
    await tab('Model aliases');
    await modelRow.getByRole('button', { name: 'Routing policy' }).click();
    await dialog.getByRole('button', { name: 'OK', exact: true }).and(page.locator('button:enabled')).waitFor();
    const healthDeadline = Date.now() + 10000;
    while (true) {
      try {
        await dialog.getByText('Primary · Healthy', { exact: true }).waitFor({ timeout: 1000 });
        break;
      } catch (error) {
        if (error.name !== 'TimeoutError' || Date.now() >= healthDeadline) throw error;
        await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
        await dialog.waitFor({ state: 'hidden' });
        await modelRow.getByRole('button', { name: 'Routing policy' }).click();
        await dialog.getByRole('button', { name: 'OK', exact: true }).and(page.locator('button:enabled')).waitFor();
      }
    }
    await dialog.getByText('Lowest load', { exact: true }).waitFor();
    assert.equal(await dialog.getByRole('spinbutton', { name: /Primary target weight/ }).inputValue(), '2');
    assert.equal(await maxFallbacks.inputValue(), '1');
    assert.equal(await retries.inputValue(), '2');
    assert.equal(await delay.inputValue(), '125');
    await dialog.getByText('Exponential with jitter', { exact: true }).waitFor();
    assert.equal(await maxRetryAfter.inputValue(), '1500');
    await dialog.getByText('503', { exact: true }).waitFor();
    assert.equal(await healthSwitch.getAttribute('aria-checked'), 'true');
    assert.equal(await threshold.inputValue(), '2');
    assert.equal(await cooldown.inputValue(), '1200');
    await dialog.getByText('Standby · Healthy', { exact: true }).waitFor();
    assert.equal(await customTriggers.getAttribute('aria-checked'), 'true');
    assert.equal(await countTimeouts.getAttribute('aria-checked'), 'false');
    assert.equal(await countTransport.getAttribute('aria-checked'), 'false');
    assert.equal(await cooldownHint.inputValue(), '120000');
    await dialog.getByText('401', { exact: true }).waitFor();
    await customTriggers.click();
    await countTimeouts.click();
    await countTransport.click();
    await cooldownHint.fill('0');
    await select(backoff, 'Fixed delay');
    const resetPolicy = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith('/fallbacks'));
    await ok();
    const reset = await resetPolicy;
    assert.equal(reset.status(), 200);
    assert.deepEqual(reset.request().postDataJSON().health_policy.trigger_statuses, null);
    assert.equal(reset.request().postDataJSON().retry_policy.backoff, 'fixed');
    await dialog.waitFor({ state: 'hidden' });
    await tab('Spend & budgets');
    await page.getByRole('switch', { name: 'Enable daily budget', exact: true }).click();
    await page.getByLabel('Daily limit', { exact: true }).fill('10');
    const budgetWrite = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith('/budget'));
    await button('Save budget').click();
    assert.equal((await budgetWrite).status(), 200);

    await select(page.getByRole('combobox', { name: 'Provider', exact: true }), 'Primary');
    await page.getByLabel('Provider model ID', { exact: true }).fill('vendor-native');
    await button('Load').click();
    const pricingSwitch = page.getByRole('switch', { name: 'Enable pricing', exact: true });
    await pricingSwitch.click();
    assert.equal(await pricingSwitch.getAttribute('aria-checked'), 'true');
    assert.equal(await page.getByRole('switch', { name: 'Enable daily budget', exact: true }).getAttribute('aria-checked'), 'true');
    await page.getByLabel(/Input per million tokens/).fill('100000');
    await page.getByLabel(/Output per million tokens/).fill('100000');
    await page.getByLabel(/Hold per attempt/).fill('1');
    const priceWrite = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().includes('/pricing/'));
    await button('Save price').click();
    assert.equal((await priceWrite).status(), 200);

    await tab('Quotas');
    await verifyConditionalQuota();
    await select(page.getByRole('combobox', { name: 'Model alias' }), 'chat');
    await page.getByLabel('Tokens per UTC day').fill('10');
    const saved = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('/llm/quotas/'));
    await button('Save quotas').click();
    assert.equal((await saved).status(), 200);
    await tab('Caller tokens');
    await button('Create token').click();
    await dialog.getByLabel('Name', { exact: true }).fill('acceptance-client');
    await select(dialog.getByLabel('Granted models'), 'chat');
    await dialog.getByLabel('Name', { exact: true }).click();
    await ok();
    const issued = page.getByRole('alert').filter({ hasText: 'Copy this token now' });
    const token = (await issued.locator('code').innerText()).trim();
    assert.ok(token.length > 32);
    const stored = await page.evaluate(() =>
      JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage)]),
    );
    assert.ok(![token, input.oldKey, input.newKey].some((v) => stored.includes(v)));
    await button('Dismiss').click();
    process.stdout.write(JSON.stringify({ token }));
  } else if (input.phase === 'chat-routing') {
    await tab('Model aliases');
    await button('Add model alias').click();
    await dialog.getByLabel('Name', { exact: true }).fill('semantic-vector');
    await select(dialog.getByLabel('Capability', { exact: true }), 'Embeddings');
    await select(dialog.getByLabel('Provider', { exact: true }), 'Primary');
    await dialog.getByLabel('Provider model ID').fill('routing-embedding');
    const created = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/llm/models'));
    await ok();
    assert.equal((await created).status(), 201);
    await dialog.waitFor({ state: 'hidden' });
    await page.getByRole('row').filter({ hasText: 'semantic-vector' }).waitFor();
    const modelRow = page.getByRole('row').filter({ hasText: 'vendor-native' });
    async function openPolicy() {
      await modelRow.getByRole('button', { name: 'Chat policy', exact: true }).click();
      await dialog.getByLabel('Chat routing mode').waitFor();
    }
    async function savePolicy() {
      const saved = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith('/chat-policy'));
      await dialog.getByRole('button', { name: 'Save Chat policy', exact: true }).click();
      const response = await saved;
      assert.equal(response.status(), 200);
      await dialog.waitFor({ state: 'hidden' });
      return response.json();
    }
    await openPolicy();
    await select(dialog.getByLabel('Chat routing mode'), 'Semantic routing');
    const active = dialog.getByRole('switch', { name: 'Keep the selected provider for this session' });
    const ttl = dialog.getByRole('spinbutton', { name: /Session idle timeout/ });
    assert.equal(await active.getAttribute('aria-checked'), 'false');
    await active.click();
    assert.equal(await ttl.inputValue(), '3600');
    await ttl.fill('120');
    await select(dialog.getByLabel('Embedding model alias'), 'semantic-vector');
    await dialog.getByRole('button', { name: 'Add routing example' }).click();
    await dialog.getByLabel('Example prompt').fill('Explain the purpose of a test fixture');
    const override = dialog.getByRole('spinbutton', { name: /Example similarity threshold/ });
    assert.equal(await override.inputValue(), '');
    await override.fill('0.91');
    await select(dialog.getByLabel('Provider', { exact: true }), 'Standby');
    const configured = await savePolicy();
    assert.deepEqual(configured.semantic_routing.session_affinity, { enabled: true, ttl_seconds: 120 });
    assert.equal(configured.semantic_routing.examples[0].threshold, 0.91);
    await openPolicy();
    assert.equal(await active.getAttribute('aria-checked'), 'true');
    assert.equal(await ttl.inputValue(), '120');
    assert.equal(await override.inputValue(), '0.91');
    await override.fill('');
    await active.click();
    const disabled = await savePolicy();
    assert.equal(disabled.semantic_routing.examples[0].threshold, undefined);
    assert.equal(disabled.semantic_routing.session_affinity?.enabled ?? false, false);
    await openPolicy();
    await select(dialog.getByLabel('Chat routing mode'), 'Ensemble');
    const streamJudge = dialog.getByRole('switch', { name: 'Allow streamed judge replies' });
    assert.equal(await streamJudge.getAttribute('aria-checked'), 'false');
    await streamJudge.click();
    const aggregate = dialog.getByRole('switch', { name: 'Show combined usage in buffered replies' });
    assert.equal(await aggregate.getAttribute('aria-checked'), 'false');
    await aggregate.click();
    await select(dialog.getByLabel('Panel providers'), 'Primary');
    await dialog.getByLabel('Panel providers').press('Escape');
    // The multi-select menu also lists Standby until its closing animation finishes.
    await page.locator('.ant-select-dropdown:visible').first().waitFor({ state: 'hidden' });
    await select(dialog.getByLabel('Judge provider'), 'Standby');
    const ensemble = await savePolicy();
    assert.equal(ensemble.semantic_routing, undefined);
    assert.equal(ensemble.ensemble.stream_judge, true);
    assert.equal(ensemble.ensemble.aggregate_usage, true);
    assert.equal(ensemble.ensemble.panel_provider_ids.length, 1);
    assert.equal(ensemble.ensemble.min_successful, 1);
    await openPolicy();
    assert.equal(await streamJudge.getAttribute('aria-checked'), 'true');
    assert.equal(await aggregate.getAttribute('aria-checked'), 'true');
    await streamJudge.click();
    const buffered = await savePolicy();
    assert.equal(buffered.ensemble.stream_judge ?? false, false);
    assert.equal(buffered.ensemble.aggregate_usage, true);
    await openPolicy();
    await aggregate.click();
    assert.equal((await savePolicy()).ensemble.aggregate_usage ?? false, false);
    await openPolicy();
    await select(dialog.getByLabel('Chat routing mode'), 'Standard routing');
    const standard = await savePolicy();
    assert.equal(standard.semantic_routing, undefined);
    assert.equal(standard.ensemble, undefined);
  } else if (input.phase === 'verify') {
    await tab('Usage');
    await page.getByText('Upstream attempts', { exact: true }).waitFor();
    for (const [name, value] of [
      ['Requests', '2'],
      ['Successful', '2'],
      ['Total tokens', '10'],
    ]) {
      // Bordered descriptions can render the label and value in adjacent table cells.
      const label = page.getByText(name, { exact: true });
      const text = await label.evaluate(
        (el) =>
          el.closest('th')?.nextElementSibling?.textContent ??
          el.closest('.ant-descriptions-item')?.querySelector('.ant-descriptions-item-content')?.textContent,
      );
      assert.equal(text?.trim(), value, name);
    }
    await tab('Caller tokens');
    const row = page.getByRole('row').filter({ hasText: 'acceptance-client' });
    await row.getByRole('button', { name: 'Granted models' }).click();
    await dialog.getByText('chat', { exact: true }).waitFor();
    await dialog.getByRole('button', { name: 'Close' }).click();
    await row.getByRole('button', { name: 'Revoke' }).click();
    const revoked = page.waitForResponse((r) => r.request().method() === 'DELETE' && r.url().includes('/tokens/'));
    await page.getByRole('button', { name: 'OK', exact: true }).click();
    assert.equal((await revoked).status(), 204);
  } else throw Error('Unknown browser phase');
} finally {
  await browser.close();
}
