// Browser-only documentation. The demo never submits an operation to a Clever instance.
import { createRequire } from 'node:module';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';
import { translate } from '../src/i18n.ts';
import { createFixtures, requestId } from './fixtures.mjs';

const { chromium } = createRequire(import.meta.url)(process.env.CLEVER_PLAYWRIGHT_MODULE || 'playwright');
const base = new URL(process.env.CLEVER_DEMO_URL || 'http://127.0.0.1:5178/console/');
assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname) && base.protocol === 'http:');
const output = resolve(import.meta.dirname, '../../../../../docs/guide/images');
const interactive = process.env.CLEVER_DEMO_INTERACTIVE === '1';
const locales = process.env.CLEVER_DEMO_LOCALE ? [process.env.CLEVER_DEMO_LOCALE] : ['en-US', 'zh-CN'];
const browser = await chromium.launch({ headless: !interactive, executablePath: process.env.CLEVER_CHROMIUM_EXECUTABLE || undefined });

async function capture(locale) {
  assert.ok(['en-US', 'zh-CN'].includes(locale));
  const t = key => translate(locale, key);
  const fixtures = createFixtures();
  const unexpected = [];
  const writes = [];
  const page = await browser.newPage({ viewport: { width: 1440, height: 960 }, deviceScaleFactor: 1,
    locale, timezoneId: 'Asia/Shanghai', serviceWorkers: 'block', reducedMotion: 'reduce' });
  page.setDefaultTimeout(8000);
  page.on('pageerror', error => unexpected.push(error.message));
  await page.clock.setFixedTime(new Date('2026-12-01T08:00:00Z'));
  await page.addInitScript(value => {
    localStorage.setItem('clever.console.locale', value);
    localStorage.setItem('clever.console.session-token', 'documentation-mock-session');
  }, locale);
  await page.route('**/*', async route => {
    const request = route.request();
    const target = new URL(request.url());
    const path = target.pathname;
    if (target.origin !== base.origin) { unexpected.push('external request'); return route.abort(); }
    if (request.method() === 'GET' && path.startsWith('/console/')) return route.continue();
    if (request.method() === 'POST' && ['/gateways', '/servers'].includes(path)) {
      const payload = request.postDataJSON();
      writes.push({ path, payload });
      const created = path === '/gateways'
        ? { id: 'gw-demo-created', tool_count: 0, resource_count: 0, prompt_count: 0 }
        : { id: 'server-demo-created', incarnation: '33333333-3333-4333-8333-333333333333', version: 1 };
      fixtures[path].push({ ...fixtures[path][0], ...payload, ...created });
      return route.fulfill({ status: 201, json: created });
    }
    if (request.method() === 'POST' && path === '/gateways/gw-demo-created/refresh') {
      const gateway = fixtures['/gateways'].find(row => row.id === 'gw-demo-created');
      if (gateway && !gateway.tool_count) {
        gateway.tool_count = 1;
        fixtures['/tools'].push({ ...fixtures['/tools'][0], name: 'city_forecast', id: 'tool-city', gateway_id: gateway.id });
        return route.fulfill({ json: { tool_count: 1 } });
      }
    }
    if (request.method() === 'POST' && path === '/tools/import-openapi') {
      const payload = request.postDataJSON();
      if (payload.dry_run === true && payload.spec?.paths?.['/stock']?.get?.operationId === 'lookupStock') {
        return route.fulfill({ json: { dry_run: true, atomic: true, created: 1, updated: 0, skipped: 0, disabled: 0,
          warnings: [], tools: [{ id: 'demo-stock', name: 'lookupStock', enabled: true, action: 'would_create' }] } });
      }
    }
    if (request.method() === 'GET' && Object.hasOwn(fixtures, path) &&
        (!path.endsWith('/usage/explain') || target.searchParams.get('request_id') === requestId)) {
      const body = fixtures[path];
      if (typeof body === 'string') return route.fulfill({ contentType: 'text/plain', body });
      return route.fulfill({ json: body });
    }
    unexpected.push(request.method() + ' ' + path);
    return route.fulfill({ status: 501, json: { detail: 'Mock operation not implemented' } });
  });
  await page.goto(base.href, { waitUntil: 'networkidle' });
  if (interactive) {
    console.log('Local mock preview open. Close the browser to exit.');
    await new Promise(resolve => browser.once('disconnected', resolve));
    return;
  }
  const content = page.locator('.console-content');
  const menu = key => page.getByRole('menuitem', { name: t(key), exact: true }).click();
  const tab = key => page.getByRole('tab', { name: t(key), exact: true }).click();
  const button = (parent, key) => {
    const text = t(key);
    // Ant Design inserts a space between two Chinese characters.
    const name = /^[一-龥]{2}$/.test(text) ? new RegExp('^' + text[0] + '\\s*' + text[1] + '$') : text;
    return parent.getByRole('button', { name, exact: true });
  };
  const dialog = page.getByRole('dialog');
  const see = value => content.getByText(value, { exact: false }).first().waitFor();
  const select = async (field, option) => {
    await field.click();
    await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: option }).first().click();
    await field.press('Escape');
  };
  async function shot(name) {
    await page.mouse.move(0, 0);
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.locator('.ant-spin-spinning:visible,.ant-skeleton:visible').first().waitFor({ state: 'hidden' });
    assert.equal(await page.locator('.ant-alert-error:visible').count(), 0, name + ' shows an error');
    assert.deepEqual(unexpected, []);
    if (await dialog.isVisible()) {
      // Wait for Ant Design to paint the modal before measuring and capturing its full height.
      await page.waitForFunction(() => {
        const modal = document.querySelector('[role="dialog"]');
        return modal && modal.checkVisibility({ opacityProperty: true, visibilityProperty: true })
          && modal.getBoundingClientRect().width > 400 && !modal.getAnimations({ subtree: true })
            .some(animation => animation.playState === 'running' && animation.effect.getTiming().iterations !== Infinity);
      });
      const height = await dialog.evaluate(node => Math.ceil(node.scrollHeight) + 160);
      await page.setViewportSize({ width: 1440, height: Math.max(960, height) });
      await dialog.evaluate(node => { node.parentElement.scrollTop = 0; });
      assert.ok((await dialog.boundingBox()).width > 400);
    }
    await page.screenshot({ path: resolve(output, name + (locale === 'en-US' ? '-en' : '') + '.png'),
      fullPage: true, animations: 'disabled' });
    console.log(locale, name);
  }
  async function closeDialog() {
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    await page.setViewportSize({ width: 1440, height: 960 });
  }
  try {
    await see(t('startRest'));
    await shot('start');
    await menu('navLlm');
    await see('Primary AI Provider');
    await shot('llm');
    await tab('llmTeamAccess');
    await select(page.getByRole('combobox', { name: t('llmTeam'), exact: true }), 'Platform Engineering');
    await see('Backup AI Provider');
    await tab('llmModels');
    await see('support-chat');
    await shot('llm-models');
    const row = alias => page.getByRole('row').filter({ hasText: alias });
    await button(row('support-chat'), 'llmFallbacks').click();
    await dialog.getByText(t('llmRouteFailover'), { exact: true }).first().waitFor();
    await dialog.locator('input[value="atlas-chat-dr"]').waitFor();
    await shot('llm-routing');
    await closeDialog();
    await button(row('code-review'), 'llmClientSetup').click();
    await dialog.getByText(/Codex · code-review/).waitFor();
    await shot('llm-client');
    await button(dialog, 'llmClientOpenCallers').click();
    await see('support-bot');
    await page.setViewportSize({ width: 1440, height: 960 });
    await shot('llm-callers');
    await tab('llmQuotas');
    await select(page.getByRole('combobox', { name: t('llmModel'), exact: true }), 'support-chat');
    await page.locator('input[value="60000"]').waitFor();
    await see('Support traffic');
    await shot('llm-quotas');
    await tab('llmSpendTab');
    await see('68.00');
    await see('provider-primary');
    await see('31.00');
    await page.setViewportSize({ width: 1580, height: 960 });
    await shot('llm-budget');
    await page.setViewportSize({ width: 1440, height: 960 });
    await tab('llmUsage');
    await see('3120000');
    await shot('llm-usage');
    await tab('llmExplain');
    await page.getByLabel(t('llmExplainRequestId'), { exact: true }).fill(requestId);
    await button(page, 'llmExplainFind').click();
    await see('atlas-chat-dr');
    await shot('llm-explain');

    for (const [file, key, expected] of [
      ['overview', 'navObservability', 'healthy'], ['gateways', 'navGateways', 'Weather MCP'],
      ['a2a', 'navA2a', 'Research Assistant'], ['grpc', 'navGrpc', 'Inventory Service'],
      ['servers', 'navServers', 'Customer Support'], ['catalog', 'navCatalog', 'get_forecast'],
      ['registry', 'navRegistry', 'Weather MCP'], ['tokens', 'navTokens', 'support-client'],
      ['workloads', 'navWorkloads', 'Support Assistant'], ['roots', 'navRoots', 'Knowledge base'],
      ['plugins', 'navPlugins', 'tool-rate-limit'], ['import-export', 'navImportExport', t('configExport')],
      ['password', 'navPassword', t('passwordCurrent')], ['audit', 'navAudit', 'Weather MCP'],
      ['identity', 'navIdentity', 'Platform Engineering'], ['sessions', 'navSessions', 'demo-ses'],
    ]) {
      await menu(key);
      await see(expected);
      await shot(file);
    }
    for (const [key, sub, expected, file] of [
      ['navCatalog', 'resources', 'Support Handbook', 'catalog-resources'],
      ['navCatalog', 'prompts', 'summarize_ticket', 'catalog-prompts'],
      ['navIdentity', 'identityUsers', 'Demo Administrator', 'identity-users'],
    ]) {
      await menu(key);
      await tab(sub);
      await see(expected);
      await shot(file);
    }
    await menu('navCatalog');
    await see('get_forecast');
    await button(content, 'catalogImport').click();
    await dialog.locator('textarea').fill(JSON.stringify({ openapi: '3.0.3', info: { title: 'Inventory', version: '1' },
      paths: { '/stock': { get: { operationId: 'lookupStock', responses: { 200: { description: 'Stock' } } } } } }, null, 2));
    await dialog.locator('input').fill('https://inventory.example.com');
    await button(dialog, 'catalogPreview').click();
    await dialog.getByText(/would_create/).waitFor();
    await shot('openapi-preview');
    await closeDialog();

    await page.setViewportSize({ width: 1440, height: 1400 });
    await menu('navGateways');
    await button(content, 'gatewayAdd').click();
    await dialog.getByLabel(t('name'), { exact: true }).fill('Example Weather');
    await dialog.getByLabel(t('endpoint'), { exact: true }).fill('https://weather.example.com/mcp');
    await shot('gateway-register');
    await dialog.locator('button[type="submit"]').click();
    await row('Example Weather').waitFor();
    assert.equal(writes[0].payload.url, 'https://weather.example.com/mcp');
    assert.equal(writes[0].payload.gateway_mode, 'catalog');

    await button(row('Example Weather'), 'discover').click();
    await row('Example Weather').getByRole('cell', { name: '1', exact: true }).waitFor();
    await page.setViewportSize({ width: 1440, height: 960 });
    await menu('navCatalog');
    await see('city_forecast');
    await shot('discovery');
    await menu('navServers');
    await button(content, 'serverCreate').click();
    await dialog.getByLabel(t('name'), { exact: true }).fill('Support Demo');
    await dialog.getByLabel(t('serverDescription'), { exact: true }).fill('Weather and knowledge tools for support');
    await select(dialog.getByRole('combobox').nth(1), 'Example Weather');
    await select(dialog.getByRole('combobox').nth(2), 'city_forecast');
    await dialog.getByLabel(t('name'), { exact: true }).click();
    await shot('server-create');
    await button(dialog, 'serverSave').click();
    await row('Support Demo').waitFor();
    assert.deepEqual(writes[1].payload.associated_tools, ['tool-city']);
    assert.equal(writes[1].payload.name, 'Support Demo');
    assert.deepEqual(writes.map(w => w.path), ['/gateways', '/servers']);
    assert.deepEqual(unexpected, []);
  } catch (error) {
    console.error(unexpected, (await page.locator('body').innerText()).slice(-1100));
    throw error;
  } finally { await page.close(); }
}

try {
  await mkdir(output, { recursive: true });
  for (const locale of locales) {
    await capture(locale);
    if (interactive) break;
  }
} finally { await browser.close(); }
