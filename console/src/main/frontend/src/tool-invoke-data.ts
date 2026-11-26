/** Clever's currently supported MCP version; keep body and singleton headers identical. */
export const MCP_VERSION = '2026-07-28';
type JsonObject = Record<string, unknown>;
function object(value: unknown): value is JsonObject { return !!value && typeof value === 'object' && !Array.isArray(value); }
function validUnicode(value: string): boolean { return !/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/u.test(value); }
/** SEP-2243 canonical RFC 4648 UTF-8 sentinel when plain HTTP header representation is unsafe. */
export function encodeMcpHeader(value: string): string {
  if (!validUnicode(value)) throw new Error('invalid_header');
  if (value.trim() !== value || /^=\?base64\?.*\?=$/s.test(value) || /[^\x20-\x7E\t]/.test(value)) {
    const bytes = new TextEncoder().encode(value);
    let binary = '';
    for (const byte of bytes) binary += String.fromCharCode(byte);
    return '=?base64?' + btoa(binary) + '?=';
  }
  return value;
}
export function toolRequest(name: string, schema: unknown, raw: string, id: string): { body: string; headers: Record<string, string> } {
  if (!name || !validUnicode(name) || !object(schema)) throw new Error('invalid_schema');
  let args: unknown;
  try { args = JSON.parse(raw); } catch { throw new Error('invalid_arguments'); }
  if (!object(args)) throw new Error('invalid_arguments');
  const headers: Record<string, string> = { 'accept': 'application/json, text/event-stream', 'mcp-protocol-version': MCP_VERSION, 'mcp-method': 'tools/call', 'mcp-name': encodeMcpHeader(name) };
  let nodes = 0, bindings = 0;
  const seen = new Set<string>();
  function walk(node: unknown, reachable: boolean, property: boolean, path: string[], depth: number): void {
    if (node === undefined) return;
    if (depth > 96 || ++nodes > 20000) throw new Error('invalid_schema');
    if (Array.isArray(node)) { for (const child of node) walk(child, false, false, path, depth + 1); return; }
    if (!object(node)) return;
    if (Object.hasOwn(node, 'x-mcp-header')) {
      const header = node['x-mcp-header'];
      const type = node.type;
      if (!reachable || !property || !path.length || typeof header !== 'string' || !/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(header) || typeof type !== 'string' || !['string','integer','boolean'].includes(type)) throw new Error('invalid_schema');
      const key = header.toLowerCase();
      if (seen.has(key) || ++bindings > 128) throw new Error('invalid_schema');
      seen.add(key);
      let value: unknown = args;
      for (const segment of path) value = object(value) && Object.hasOwn(value, segment) ? value[segment] : undefined;
      if (value !== undefined && value !== null) {
        if ((type === 'string' && typeof value !== 'string') || (type === 'boolean' && typeof value !== 'boolean') || (type === 'integer' && (typeof value !== 'number' || !Number.isSafeInteger(value)))) throw new Error('invalid_arguments');
        headers['mcp-param-' + key] = encodeMcpHeader(String(value));
      }
    }
    for (const [key, child] of Object.entries(node)) {
      if (reachable && key === 'properties' && object(child)) {
        for (const [prop, sub] of Object.entries(child)) walk(sub, true, true, [...path, prop], depth + 1);
      } else if (key !== 'x-mcp-header') walk(child, false, false, path, depth + 1);
    }
  }
  walk(schema, true, false, [], 0);
  // Keep the user's raw JSON object in the wire request. Re-serializing parsed JS numbers
  // would silently change large integers or high-precision decimals before execution.
  const meta = JSON.stringify({ 'io.modelcontextprotocol/protocolVersion': MCP_VERSION, 'io.modelcontextprotocol/clientCapabilities': {} });
  const body = `{"jsonrpc":"2.0","id":${JSON.stringify(id)},"method":"tools/call","params":{"name":${JSON.stringify(name)},"arguments":${raw},"_meta":${meta}}}`;
  return { headers, body };
}
export function toolResponse(value: unknown, id: string): { result?: unknown; error?: unknown; status: 'success' | 'error' | 'incomplete' } {
  if (!object(value) || value.jsonrpc !== '2.0' || value.id !== id || Object.hasOwn(value, 'result') === Object.hasOwn(value, 'error')) throw new Error('invalid_response');
  if (Object.hasOwn(value, 'error')) {
    if (!object(value.error) || !Number.isInteger(value.error.code) || typeof value.error.message !== 'string') throw new Error('invalid_response');
    return { error: value.error, status: 'error' };
  }
  if (!object(value.result) || typeof value.result.resultType !== 'string') throw new Error('invalid_response');
  if (value.result.resultType === 'task' || value.result.resultType === 'input_required') return { result: value.result, status: 'incomplete' };
  if (value.result.resultType !== 'complete' || !Array.isArray(value.result.content) || (value.result.isError !== undefined && typeof value.result.isError !== 'boolean')) throw new Error('invalid_response');
  return { result: value.result, status: value.result.isError === true ? 'error' : 'success' };
}

/** Any transport or response failure after calling the API can follow a committed side effect. */
export class ToolOutcomeUnknownError extends Error {
  constructor() { super('outcome_unknown'); this.name = 'ToolOutcomeUnknownError'; }
}
export async function executeTool(api: (path: string, init?: RequestInit) => Promise<unknown>, name: string,
  schema: unknown, raw: string, id: string, signal: AbortSignal) {
  const request = toolRequest(name, schema, raw, id);
  if (signal.aborted) throw new DOMException('Request was cancelled before dispatch', 'AbortError');
  try {
    const value = await api('/mcp', { method: 'POST', ...request, signal, cache: 'no-store' });
    return toolResponse(value, id);
  } catch {
    throw new ToolOutcomeUnknownError();
  }
}
