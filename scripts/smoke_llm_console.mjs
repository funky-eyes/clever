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
    const modelRow = page.getByRole('row').filter({ hasText: 'vendor-native' });
    await modelRow.getByRole('button', { name: 'Routing policy' }).click();
    await dialog.getByRole('button', { name: 'Add fallback target' }).click();
    await select(dialog.getByLabel('Provider', { exact: true }), 'Standby');
    await dialog.getByLabel('Provider model ID').fill('standby-native');
    const routingStrategy = dialog.getByLabel('Routing strategy', { exact: true });
    await select(routingStrategy, 'Lowest cost');
    await dialog.getByText('Uses current model prices in a common currency.', { exact: true }).waitFor();
    await select(routingStrategy, 'Lowest latency');
    await dialog.getByText('Uses recent successful calls for this team and model alias.', { exact: true }).waitFor();
    await select(routingStrategy, 'Lowest load');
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
    await maxRetryAfter.fill('1500');
    await select(dialog.getByLabel('Retryable upstream statuses'), '503');
    await dialog.getByText('Retry policy', { exact: true }).click();
    const healthSwitch = dialog.getByRole('switch', { name: 'Enable target health checks' });
    const threshold = dialog.getByRole('spinbutton', { name: /Consecutive failures/ });
    const cooldown = dialog.getByRole('spinbutton', { name: /Cooldown duration/ });
    assert.equal(await healthSwitch.getAttribute('aria-checked'), 'false');
    await healthSwitch.click();
    await threshold.fill('2');
    await cooldown.fill('1200');
    const savedTargets = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith('/fallbacks'));
    await ok();
    assert.equal((await savedTargets).status(), 200);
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
    assert.equal(await maxRetryAfter.inputValue(), '1500');
    await dialog.getByText('503', { exact: true }).waitFor();
    assert.equal(await healthSwitch.getAttribute('aria-checked'), 'true');
    assert.equal(await threshold.inputValue(), '2');
    assert.equal(await cooldown.inputValue(), '1200');
    await dialog.getByText('Standby · Healthy', { exact: true }).waitFor();
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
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
