// Exercise the sign-in boundary in a fresh context. No external traffic or real credentials.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { createFixtures } from './fixtures.mjs';

const { chromium } = createRequire(import.meta.url)(process.env.CLEVER_PLAYWRIGHT_MODULE || 'playwright');
const base = new URL(process.env.CLEVER_DEMO_URL || 'http://127.0.0.1:5178/console/');
assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname) && base.protocol === 'http:');
const browser = await chromium.launch({ executablePath: process.env.CLEVER_CHROMIUM_EXECUTABLE || undefined });
try {
  const page = await browser.newPage({ locale: 'en-US', serviceWorkers: 'block' });
  page.setDefaultTimeout(7000);
  const data = createFixtures();
  const unexpected = [];
  let role = 'admin';
  page.on('pageerror', error => unexpected.push(error.message));
  await page.route('**/*', route => {
    const request = route.request();
    const target = new URL(request.url());
    const path = target.pathname;
    if (target.origin === base.origin) {
      if (request.method() === 'GET' && path.startsWith('/console/')) return route.continue();
      if (request.method() === 'POST' && path === '/auth/login')
        return route.fulfill({ json: { token_use: 'session', access_token: 'mock-session' } });
      if (request.method() === 'GET' && Object.hasOwn(data, path)) {
        if (role === 'expired') return route.fulfill({ status: 401, json: {} });
        if (role === 'member' && path !== '/teams') return route.fulfill({ status: 403, json: {} });
        if (role === 'outage' && path === '/tools') return route.fulfill({ status: 503, json: {} });
        return route.fulfill({ json: data[path] });
      }
    }
    unexpected.push(request.method() + ' ' + path);
    return route.abort();
  });
  const menu = name => page.getByRole('menuitem', { name, exact: true });
  const heading = name => page.getByRole('heading', { name, exact: true }).first();
  const cards = page.locator('.start-grid button');
  await page.goto(base.href, { waitUntil: 'networkidle' });
  await page.locator('input[autocomplete=username]').fill('demo');
  await page.locator('input[autocomplete=current-password]').fill('fictional');
  await page.locator('button[type=submit]').click();
  await heading('Get started').waitFor();
  await cards.nth(2).waitFor();
  for (const [index, title] of ['LLM gateway', 'MCP Services', 'Tools, Resources & Prompts'].entries()) {
    await cards.nth(index).click();
    await heading(title).waitFor();
    await menu('Get started').click();
  }
  await page.reload();
  await heading('MCP Services').waitFor();
  role = 'member';
  await menu('Get started').click();
  await cards.first().waitFor();
  assert.equal(await cards.count(), 1);
  assert.match(await cards.first().innerText(), /LLM/);
  role = 'outage';
  await menu('MCP Services').click();
  await menu('Get started').click();
  await page.locator('.start-error button').waitFor();
  assert.equal(await cards.count(), 2);
  role = 'admin';
  await page.locator('.start-error button').click();
  await cards.nth(2).waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
  await page.setViewportSize({ width: 1440, height: 960 });
  role = 'expired';
  await menu('MCP Services').click();
  await page.locator('input[autocomplete=username]').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('clever.console.session-token')), null);
  assert.deepEqual(unexpected, []);
  console.log('First visit, three destinations, return, team access, outage, retry, mobile and expiry passed');
} finally {
  await browser.close();
}
