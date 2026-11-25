export type GatewayAuth = 'open' | 'static-bearer' | 'static-api-key' | 'vault-bearer' | 'vault-api-key' | 'oauth';
export type Gateway = {
  id: string; name: string; url: string; transport: string; auth_type: string;
  enabled: boolean; gateway_mode: string; oauth_configured: boolean;
  visibility: 'public' | 'private' | 'team'; team_id: string | null;
  add_headers: Record<string, string>; remove_headers: string[]; version: number;
  tool_count: number; resource_count: number; prompt_count: number;
};
export type GatewayFields = {
  name: string; url: string; transport: string; auth_type: GatewayAuth; gateway_mode: string;
  enabled: boolean; visibility: Gateway['visibility']; team_id?: string;
  header_entries?: Array<{ name: string; value: string; original_name?: string }>;
  header_removals?: string[];
  headers_json?: string; oauth_json?: string; remove_headers?: string[];
};
const authTypes: string[] = ['open', 'static-bearer', 'static-api-key', 'vault-bearer', 'vault-api-key', 'oauth'];
export function readGateways(value: unknown): Gateway[] {
  if (!Array.isArray(value) || value.some(entry => {
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) return true;
    const g = entry as Record<string, unknown>;
    return typeof g.id !== 'string' || typeof g.name !== 'string' || typeof g.url !== 'string'
      || typeof g.transport !== 'string' || typeof g.auth_type !== 'string' || typeof g.gateway_mode !== 'string'
      || typeof g.enabled !== 'boolean' || typeof g.oauth_configured !== 'boolean'
      || !['public', 'private', 'team'].includes(String(g.visibility)) || !(g.team_id === null || typeof g.team_id === 'string')
      || !g.add_headers || typeof g.add_headers !== 'object' || Array.isArray(g.add_headers)
      || !Object.values(g.add_headers).every(v => typeof v === 'string')
      || !Array.isArray(g.remove_headers) || !g.remove_headers.every((v: unknown) => typeof v === 'string')
      || !Number.isSafeInteger(g.version) || typeof g.tool_count !== 'number' || typeof g.prompt_count !== 'number' || typeof g.resource_count !== 'number';
  })) throw new Error('invalid_response');
  return value as Gateway[];
}
export function gatewayAuth(value: string): GatewayAuth | null {
  const v = value?.trim().toLowerCase();
  return authTypes.includes(v) ? v as GatewayAuth : null;
}
function staticAuthHeader(value: GatewayAuth | null): string | null {
  if (value === 'static-bearer') return 'Authorization';
  if (value === 'static-api-key') return 'x-api-key';
  return null;
}
export function normalizeGatewayEndpoint(value: string): string {
  const endpoint = value.trim();
  if (!endpoint || /^[a-z][a-z\d+.-]*:\/\//i.test(endpoint)) return endpoint;
  if (endpoint.startsWith('//')) return `http:${endpoint}`;
  return `http://${endpoint}`;
}
export function isValidGatewayEndpoint(value: string): boolean {
  try {
    const endpoint = new URL(normalizeGatewayEndpoint(value));
    return (endpoint.protocol === 'http:' || endpoint.protocol === 'https:') && !!endpoint.hostname;
  } catch {
    return false;
  }
}
function object(text: string): Record<string, unknown> {
  let result: unknown;
  try { result = JSON.parse(text); } catch { throw new Error('invalid_json'); }
  if (!result || Array.isArray(result) || typeof result !== 'object') throw new Error('invalid_json');
  return result as Record<string, unknown>;
}
export function gatewayPayload(fields: GatewayFields, existing?: Gateway): Record<string, unknown> {
  const changedAuth = !!existing && gatewayAuth(existing.auth_type) !== fields.auth_type;
  const removeHeaders: string[] = [];
  const removedNames = new Set<string>();
  for (const rawName of fields.remove_headers ?? []) {
    const name = typeof rawName === 'string' ? rawName.trim() : '';
    if (!name) continue;
    const normalizedName = name.toLowerCase();
    if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name) || removedNames.has(normalizedName)) {
      throw new Error('invalid_headers');
    }
    removedNames.add(normalizedName);
    removeHeaders.push(name);
  }
  const payload: Record<string, unknown> = {
    name: fields.name.trim(), url: normalizeGatewayEndpoint(fields.url), transport: fields.transport,
    enabled: fields.enabled, visibility: fields.visibility, team_id: fields.visibility === 'team' ? fields.team_id?.trim() : null,
    auth_type: fields.auth_type,
    remove_headers: removeHeaders,
  };
  if (existing) payload.version = existing.version;
  else payload.gateway_mode = fields.gateway_mode;
  const replacement = fields.headers_json?.trim();
  const headerEntries = fields.header_entries ?? [];
  const patch: Record<string, string> = {};
  const seen = new Set<string>();
  const removals = new Map((fields.header_removals ?? []).map(name => [name.toLowerCase(), name]));
  if (changedAuth && existing) {
    for (const name of [staticAuthHeader(gatewayAuth(existing.auth_type)), staticAuthHeader(fields.auth_type)]) {
      if (name) removals.set(name.toLowerCase(), name);
    }
  }
  for (const entry of headerEntries) {
    const name = typeof entry?.name === 'string' ? entry.name.trim() : '';
    const value = typeof entry?.value === 'string' ? entry.value : '';
    const originalName = typeof entry?.original_name === 'string' ? entry.original_name : '';
    if (!name) continue;
    const normalizedName = name.toLowerCase();
    if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name) || /[\r\n]/.test(value) || seen.has(normalizedName)) {
      throw new Error('invalid_headers');
    }
    seen.add(normalizedName);
    if (originalName && normalizedName === originalName.toLowerCase() && value === '') continue;
    if (!value) throw new Error('invalid_headers');
    if (originalName && normalizedName !== originalName.toLowerCase()) removals.set(originalName.toLowerCase(), originalName);
    Object.defineProperty(patch, name, { value, enumerable: true, configurable: true, writable: true });
  }
  const replacementHeaders = replacement ? object(replacement) : null;
  if (replacementHeaders && Object.entries(replacementHeaders).some(([key, value]) => !/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(key) || typeof value !== 'string' || /[\r\n]/.test(value) || value === '********')) {
    throw new Error('invalid_json');
  }
  if (replacementHeaders) payload.add_headers = replacementHeaders;
  else if (existing) {
    if (Object.keys(patch).length > 0) payload.add_headers_patch = patch;
    if (removals.size > 0) payload.add_headers_remove = [...removals.values()];
  } else {
    const headers: Record<string, string> = {};
    for (const [name, value] of Object.entries(patch)) Object.defineProperty(headers, name, { value, enumerable: true, configurable: true, writable: true });
    payload.add_headers = headers;
  }
  const requestedHeaders = replacementHeaders ?? patch;
  const expectedHeaderName = fields.auth_type === 'static-bearer' ? 'authorization' : 'x-api-key';
  const expectedHeaderChanged = !existing || changedAuth
    || replacementHeaders !== null
    || removals.has(expectedHeaderName)
    || Object.keys(requestedHeaders).some(name => name.toLowerCase() === expectedHeaderName);
  if (fields.auth_type === 'static-bearer' || fields.auth_type === 'static-api-key') {
    if (expectedHeaderChanged) {
      const values = Object.entries(requestedHeaders).filter(([key]) => key.toLowerCase() === expectedHeaderName).map(([, value]) => value);
      const secret = values[0];
      if (values.length !== 1 || typeof secret !== 'string' || !secret.trim()
        || (expectedHeaderName === 'authorization' && !/^Bearer\s+\S/i.test(secret))) throw new Error('secret_required');
    }
  }
  if (fields.auth_type === 'oauth') {
    if (fields.oauth_json?.trim()) payload.oauth_config = object(fields.oauth_json);
    else if (!existing || changedAuth || !existing.oauth_configured) throw new Error('secret_required');
  } else if (changedAuth) payload.oauth_config = null;
  return payload;
}
