import test from 'node:test';
import assert from 'node:assert/strict';
import { MCP_VERSION, encodeMcpHeader, executeTool, toolRequest, toolResponse, ToolOutcomeUnknownError } from '../src/tool-invoke-data.ts';

test('builds the supported MCP envelope with nested SEP-2243 headers', () => {
  const schema = { type:'object', properties:{ nested:{type:'object', properties:{ user:{type:'string','x-mcp-header':'User'}, count:{type:'integer','x-mcp-header':'Count'} }} } };
  const request = toolRequest('工具', schema, '{"nested":{"user":" 张三 ","count":42}}', '1');
  assert.equal(request.headers['mcp-name'], '=?base64?5bel5YW3?=');
  assert.equal(request.headers['mcp-param-user'], '=?base64?IOW8oOS4iSA=?=');
  assert.equal(request.headers['mcp-param-count'], '42');
  assert.equal(request.headers['mcp-protocol-version'], MCP_VERSION);
  const body = JSON.parse(request.body);
  assert.equal(body.params._meta['io.modelcontextprotocol/protocolVersion'], MCP_VERSION);
  assert.deepEqual(body.params.arguments, {nested:{user:' 张三 ',count:42}});
  assert.equal(body.method, 'tools/call');
  assert.equal(encodeMcpHeader('=?base64?QQ==?='), '=?base64?PT9iYXNlNjQ/UVE9PT89?=');
});
test('network, cancellation after dispatch, and invalid replies leave execution outcome unknown', async () => {
  let calls = 0;
  const signal = new AbortController().signal;
  const failing = async () => { calls++; throw new TypeError('network lost'); };
  await assert.rejects(executeTool(failing, 'x', {}, '{}', '1', signal), ToolOutcomeUnknownError);
  assert.equal(calls, 1);
  await assert.rejects(executeTool(failing, 'x', {}, '[]', '1', signal), /invalid_arguments/);
  assert.equal(calls, 1);
  await assert.rejects(executeTool(async () => ({jsonrpc:'2.0', id:'wrong', result:{}}), 'x', {}, '{}', '1', signal), ToolOutcomeUnknownError);
  const controller = new AbortController();
  await assert.rejects(executeTool(async () => { controller.abort(); throw new DOMException('cancelled', 'AbortError'); }, 'x', {}, '{}', '1', controller.signal), ToolOutcomeUnknownError);
  const preAbort = new AbortController(); preAbort.abort();
  await assert.rejects(executeTool(failing, 'x', {}, '{}', '1', preAbort.signal), { name: 'AbortError' });
  assert.equal(calls, 1);
});
test('rejects non-object args, ambiguous, misplaced or over-budget annotations', () => {
  assert.throws(() => toolRequest('x', null, '{}', '1'), /invalid_schema/);
  for (const value of ['[]', 'null', '4', '{']) assert.throws(() => toolRequest('x', {}, value, '1'), /invalid_arguments/);
  const duplicate = {properties:{a:{type:'string','x-mcp-header':'K'}, b:{type:'string','x-mcp-header':'k'}}};
  assert.throws(() => toolRequest('x', duplicate, '{}', '1'), /invalid_schema/);
  assert.throws(() => toolRequest('x', {allOf:[{type:'string','x-mcp-header':'K'}]}, '{}', '1'), /invalid_schema/);
  let nested = {}; for (let i=0;i<98;i++) nested = {properties:{x:nested}};
  assert.throws(() => toolRequest('x', nested, '{}', '1'), /invalid_schema/);
  assert.throws(() => toolRequest('x', {properties:{n:{type:'integer','x-mcp-header':'n'}}}, '{"n":9007199254740992}', '1'), /invalid_arguments/);
});
test('requires correlated JSON-RPC result and presents tool or protocol errors as failures', () => {
  assert.equal(toolResponse({jsonrpc:'2.0',id:'1',result:{resultType:'complete',content:[],isError:true}}, '1').status, 'error');
  assert.equal(toolResponse({jsonrpc:'2.0',id:'1',error:{code:-32602,message:'bad'}}, '1').status, 'error');
  assert.equal(toolResponse({jsonrpc:'2.0',id:'1',result:{resultType:'input_required'}}, '1').status, 'incomplete');
  assert.match(toolRequest('x', {}, '{"n":9007199254740993}', '1').body, /9007199254740993/);
  assert.throws(() => toolResponse({jsonrpc:'2.0',id:'other',result:{content:[]}}, '1'), /invalid_response/);
  assert.throws(() => toolResponse({jsonrpc:'2.0',id:'1',result:{content:[]},error:{}}, '1'), /invalid_response/);
});
