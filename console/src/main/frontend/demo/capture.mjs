// Run only against a local Vite server. All API requests are intercepted in-browser.
import { createRequire } from 'node:module';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';
import { createFixtures } from './fixtures.mjs';

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.CLEVER_PLAYWRIGHT_MODULE || 'playwright');
const base = process.env.CLEVER_DEMO_URL || 'http://127.0.0.1:5178/console/';
const url = new URL(base);
if (!['127.0.0.1', 'localhost', '::1'].includes(url.hostname) || url.protocol !== 'http:') throw new Error('Demo must use a local HTTP server');
const output = resolve(import.meta.dirname, '../../../../../docs/guide/images');
await mkdir(output, { recursive: true });
const fixtures = createFixtures();
const unexpected = [];
const writes = [];
const interactive = process.env.CLEVER_DEMO_INTERACTIVE === '1';
const browser = await chromium.launch({headless:!interactive, executablePath:process.env.CLEVER_CHROMIUM_EXECUTABLE || undefined});
const page = await browser.newPage({viewport:{width:1440,height:960}, deviceScaleFactor:1, locale:'zh-CN', timezoneId:'Asia/Shanghai'});
page.setDefaultTimeout(10000);
await page.clock.setFixedTime(new Date('2026-12-01T08:00:00Z'));
await page.addInitScript(() => { localStorage.setItem('clever.console.locale','zh-CN'); localStorage.setItem('clever.console.session-token','documentation-mock-session'); });
await page.route('**/*', async route => {
  const request = route.request();
  const target = new URL(request.url());
  if (target.origin !== url.origin) { unexpected.push(`external: ${target.origin}`); return route.abort(); }
  if (target.pathname.startsWith('/console/') || target.pathname === '/@vite/client' || target.pathname.startsWith('/node_modules/')) return route.continue();
  if (request.method() === 'POST' && ['/gateways', '/servers'].includes(target.pathname)) {
    const payload = request.postDataJSON();
    writes.push({path:target.pathname, payload});
    if (target.pathname === '/gateways') fixtures['/gateways'].push({ ...fixtures['/gateways'][0], ...payload, id:'gw-demo-created', tool_count:0, resource_count:0, prompt_count:0 });
    else fixtures['/servers'].push({ ...fixtures['/servers'][0], ...payload, id:'server-demo-created', incarnation:'33333333-3333-4333-8333-333333333333', version:1 });
    return route.fulfill({status:201,json:{id:'demo-created'}});
  }
  if (request.method() !== 'GET') { unexpected.push(`${request.method()} ${target.pathname}`); return route.fulfill({status:501,json:{detail:'Mock operation not implemented'}}); }
  const body = fixtures[target.pathname];
  if (body === undefined) { unexpected.push(`GET ${target.pathname}`); return route.fulfill({status:404,json:{detail:'Mock endpoint not implemented'}}); }
  if (typeof body === 'string') return route.fulfill({status:200,contentType:'text/plain',body});
  return route.fulfill({status:200,json:body});
});
if (interactive) {
  await page.goto(base, {waitUntil:'networkidle'});
  console.log('Local mock preview is open. Close the browser to exit.');
  await new Promise(resolve => browser.once('disconnected', resolve));
  process.exit(0);
}
const menus = [
 ['overview','概览','healthy'],['gateways','MCP 服务','Weather MCP'],['a2a','A2A 智能体','Research Assistant'],['grpc','gRPC 服务','Inventory Service'],['servers','MCP 虚拟服务','Customer Support'],['catalog','工具、资源与提示词','get_forecast'],['registry','MCP 目录','Weather MCP'],['llm','LLM 网关','Primary AI Provider'],['tokens','API 令牌','support-client'],['workloads','工作负载身份','Support Assistant'],['roots','根目录','Knowledge base'],['plugins','插件治理','tool-rate-limit'],['import-export','导入 / 导出','导出'],['password','修改密码','当前密码'],['audit','审计日志','Weather MCP'],['identity','用户与团队','Platform Engineering'],['sessions','我的会话','demo-ses']
];
try {
  await page.goto(base, {waitUntil:'networkidle'});
  for (const [name,label,expected] of process.env.CLEVER_DEMO_FORMS_ONLY ? [] : menus) {
    await page.getByRole('menuitem',{name:label,exact:true}).click();
    await page.locator('.console-content').getByText(expected,{exact:false}).first().waitFor();
    assert.equal(await page.locator('.console-content .ant-alert-error').count(),0,`${name} shows an error`);
    await page.screenshot({path:resolve(output,`${name}.png`),fullPage:true,animations:'disabled'});
    console.log(`${name}: ${(await page.locator('.console-content').innerText()).slice(0,160).replaceAll('\n',' | ')}`);
  }
  if (!process.env.CLEVER_DEMO_FORMS_ONLY) {
    for (const [menu,tab,expected,file] of [
      ['工具、资源与提示词','资源','Support Handbook','catalog-resources'],
      ['工具、资源与提示词','提示词','summarize_ticket','catalog-prompts'],
      ['LLM 网关','模型别名','support-chat','llm-models'],
      ['用户与团队','用户','Demo Administrator','identity-users'],
    ]) {
      await page.getByRole('menuitem',{name:menu,exact:true}).click();
      await page.getByRole('tab',{name:tab,exact:true}).click();
      await page.locator('.console-content').getByText(expected,{exact:false}).first().waitFor();
      assert.equal(await page.locator('.console-content .ant-alert-error').count(),0,`${file} shows an error`);
      await page.screenshot({path:resolve(output,`${file}.png`),fullPage:true,animations:'disabled'});
    }
  }
  await page.setViewportSize({width:1440,height:1400});
  await page.getByRole('menuitem',{name:'MCP 服务',exact:true}).click();
  await page.getByRole('button',{name:'注册 MCP 服务',exact:true}).click();
  let dialog = page.getByRole('dialog');
  await dialog.getByLabel('名称',{exact:true}).fill('Example Weather');
  await dialog.getByLabel('MCP 端点',{exact:true}).fill('https://weather.example.com/mcp');
  await page.screenshot({path:resolve(output,'gateway-register.png'),fullPage:true,animations:'disabled'});
  await dialog.locator('button[type="submit"]').click();
  await page.getByRole('row').filter({hasText:'Example Weather'}).waitFor();
  assert.equal(writes[0].payload.url,'https://weather.example.com/mcp');
  assert.equal(writes[0].payload.gateway_mode,'catalog');

  await page.getByRole('menuitem',{name:'MCP 虚拟服务',exact:true}).click();
  await page.getByRole('button',{name:'创建 MCP 虚拟服务',exact:true}).click();
  dialog = page.getByRole('dialog');
  await dialog.getByLabel('名称',{exact:true}).fill('Support Demo');
  await dialog.getByLabel('描述',{exact:true}).fill('Weather and knowledge tools for support');
  const source = dialog.getByRole('combobox').nth(1);
  await source.click();
  await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({hasText:'Weather MCP'}).first().click();
  await source.press('Escape');
  await dialog.getByRole('combobox').nth(2).click();
  await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({hasText:'get_forecast'}).first().click();
  await dialog.getByRole('combobox').nth(2).press('Escape');
  await dialog.getByLabel('名称',{exact:true}).click();
  await page.screenshot({path:resolve(output,'server-create.png'),fullPage:true,animations:'disabled'});
  await dialog.getByRole('button',{name:/保\s*存/}).click();
  await page.getByRole('row').filter({hasText:'Support Demo'}).waitFor();
  assert.deepEqual(writes[1].payload.associated_tools,['tool-weather']);
  assert.equal(writes[1].payload.name,'Support Demo');
  console.log('Unexpected API calls:',JSON.stringify(unexpected));
  assert.equal(unexpected.length,0,'Every API used by a captured view must have a fixture');
} finally { await browser.close(); }
