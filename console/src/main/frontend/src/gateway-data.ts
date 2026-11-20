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
  headers_json?: string; oauth_json?: string; remove_headers?: string;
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
function object(text: string): Record<string, unknown> {
  let result: unknown;
  try { result = JSON.parse(text); } catch { throw new Error('invalid_json'); }
  if (!result || Array.isArray(result) || typeof result !== 'object') throw new Error('invalid_json');
  return result as Record<string, unknown>;
}
export function gatewayPayload(fields: GatewayFields, existing?: Gateway): Record<string, unknown> {
  const changedAuth = !!existing && gatewayAuth(existing.auth_type) !== fields.auth_type;
  const payload: Record<string, unknown> = {
    name: fields.name.trim(), url: fields.url.trim(), transport: fields.transport,
    enabled: fields.enabled, visibility: fields.visibility, team_id: fields.visibility === 'team' ? fields.team_id?.trim() : null,
    auth_type: fields.auth_type,
    remove_headers: (fields.remove_headers ?? '').split(',').map(x => x.trim()).filter(Boolean),
  };
  if (existing) payload.version = existing.version;
  else payload.gateway_mode = fields.gateway_mode;
  const replacement = fields.headers_json?.trim();
  if (replacement) {
    const headers = object(replacement);
    if (Object.entries(headers).some(([key, value]) => !key.trim() || typeof value !== 'string' || value === '********')) throw new Error('invalid_json');
    payload.add_headers = headers;
  } else if (!existing || changedAuth) payload.add_headers = {};
  const headers = payload.add_headers as Record<string, string> | undefined;
  if (fields.auth_type === 'static-bearer' || fields.auth_type === 'static-api-key') {
    if (!existing || changedAuth || replacement) {
      const expected = fields.auth_type === 'static-bearer' ? 'authorization' : 'x-api-key';
      const values = Object.entries(headers ?? {}).filter(([key]) => key.toLowerCase() === expected).map(([, value]) => value);
      if (values.length !== 1 || !values[0].trim() || (expected === 'authorization' && !/^Bearer\s+\S/i.test(values[0]))) throw new Error('secret_required');
    }
  }
  if (fields.auth_type === 'oauth') {
    if (fields.oauth_json?.trim()) payload.oauth_config = object(fields.oauth_json);
    else if (!existing || changedAuth || !existing.oauth_configured) throw new Error('secret_required');
  } else if (changedAuth) payload.oauth_config = null;
  return payload;
}
