export type AgentAuth = 'none' | 'bearer' | 'basic' | 'api_key';
export type Agent = {
  id: string; name: string; endpoint_url: string; agent_type: 'jsonrpc' | 'generic';
  protocol_version: string; description: string | null; passthrough_headers: string[];
  auth_type: string | null; auth_configured: boolean; tags: string[]; timeout_ms: number | null;
  enabled: boolean; visibility: 'public' | 'private' | 'team'; team_id: string | null;
  version: number;
};
export type AgentFields = {
  name: string; endpoint_url: string; agent_type: Agent['agent_type']; protocol_version: string;
  description?: string; passthrough_headers?: string; tags?: string; timeout_ms?: number | null;
  enabled: boolean; visibility: Agent['visibility']; team_id?: string; auth_type: AgentAuth;
  token?: string; username?: string; password?: string; api_header?: string; api_value?: string;
};

const csv = (value?: string) => (value ?? '').split(',').map(s => s.trim()).filter(Boolean);
export function readAgents(value: unknown): Agent[] {
  if (!Array.isArray(value) || value.some(entry => {
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) return true;
    const a = entry as Record<string, unknown>;
    return typeof a.id !== 'string' || typeof a.name !== 'string' || typeof a.endpoint_url !== 'string'
      || typeof a.agent_type !== 'string' || typeof a.protocol_version !== 'string'
      || !(a.description === null || typeof a.description === 'string')
      || !Array.isArray(a.passthrough_headers) || !a.passthrough_headers.every((v: unknown) => typeof v === 'string')
      || !Array.isArray(a.tags) || !a.tags.every((v: unknown) => typeof v === 'string')
      || !(a.auth_type === null || typeof a.auth_type === 'string') || typeof a.auth_configured !== 'boolean'
      || typeof a.enabled !== 'boolean' || !['public', 'private', 'team'].includes(String(a.visibility))
      || !(a.team_id === null || typeof a.team_id === 'string') || !Number.isSafeInteger(a.version)
      || !(a.timeout_ms === null || typeof a.timeout_ms === 'number');
  })) throw new Error('invalid_response');
  return value as Agent[];
}
export function normalizedAuth(value: string | null): AgentAuth | null {
  const type = value?.trim().toLowerCase() || 'none';
  if (type === 'apikey') return 'api_key';
  return type === 'none' || type === 'bearer' || type === 'basic' || type === 'api_key' ? type : null;
}
export function agentPayload(fields: AgentFields, existing?: Agent): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    name: fields.name.trim(), endpoint_url: fields.endpoint_url.trim(), agent_type: fields.agent_type,
    protocol_version: fields.protocol_version.trim(), description: fields.description?.trim() || null,
    passthrough_headers: csv(fields.passthrough_headers), tags: csv(fields.tags),
    timeout_ms: fields.timeout_ms ?? null, enabled: fields.enabled, visibility: fields.visibility,
    team_id: fields.visibility === 'team' ? fields.team_id?.trim() : null,
    auth_type: fields.auth_type,
  };
  if (existing) payload.version = existing.version;
  const priorType = normalizedAuth(existing?.auth_type ?? null);
  const hasNew = fields.auth_type === 'bearer' ? !!fields.token : fields.auth_type === 'basic'
    ? !!fields.username || !!fields.password : fields.auth_type === 'api_key'
      ? !!fields.api_header || !!fields.api_value : false;
  if (fields.auth_type !== 'none' && (!existing || fields.auth_type !== priorType || hasNew)) {
    if (fields.auth_type === 'bearer' && fields.token) payload.auth_config = { token: fields.token };
    else if (fields.auth_type === 'basic' && fields.username && fields.password) {
      payload.auth_config = { username: fields.username, password: fields.password };
    } else if (fields.auth_type === 'api_key' && fields.api_header && fields.api_value) {
      payload.auth_config = { header: fields.api_header, value: fields.api_value };
    } else throw new Error('credential_required');
  }
  return payload;
}

export function invokePayload(method: string | undefined, text: string): string {
  let parameters: unknown;
  try { parameters = JSON.parse(text); } catch { throw new Error('invalid_parameters'); }
  if (parameters === null || typeof parameters !== 'object') throw new Error('invalid_parameters');
  // Embed only a single validated JSON value; serializing the parsed copy would round numbers.
  const name = method?.trim();
  return `{${name ? `"method":${JSON.stringify(name)},` : ''}"parameters":${text}}`;
}
