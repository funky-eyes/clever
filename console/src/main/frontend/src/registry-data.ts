export type RegistryServer = {
  id: string; name: string; url: string; tags: string[]; description?: string;
  category?: string; provider?: string; auth_type?: string; transport?: string;
  is_registered: boolean; requires_oauth_config: boolean; is_available: boolean;
};
export type RegistryPageData = { servers: RegistryServer[]; total: number; categories: string[]; auth_types: string[]; providers: string[]; all_tags: string[] };
export type RegistryRegistration = { name: string; visibility: 'private' | 'public' | 'team'; team_id?: string; api_key?: string };

export function readRegistryPage(value: unknown): RegistryPageData {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid catalog response');
  const result = value as Record<string, unknown>;
  if (!Array.isArray(result.servers) || !Number.isInteger(result.total) || (result.total as number) < result.servers.length) throw new TypeError('Invalid catalog response');
  for (const field of ['categories', 'auth_types', 'providers', 'all_tags']) {
    if (!Array.isArray(result[field]) || !(result[field] as unknown[]).every(item => typeof item === 'string')) throw new TypeError('Invalid catalog filters');
  }
  for (const raw of result.servers) {
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) throw new TypeError('Invalid catalog server');
    const item = raw as Record<string, unknown>;
    if (!['id','name','url'].every(key => typeof item[key] === 'string' && !!(item[key] as string).trim()) ||
        !['is_registered','requires_oauth_config','is_available'].every(key => typeof item[key] === 'boolean') ||
        !Array.isArray(item.tags) || !item.tags.every(tag => typeof tag === 'string')) throw new TypeError('Invalid catalog server');
    for (const key of ['description','category','provider','auth_type','transport']) {
      if (item[key] != null && typeof item[key] !== 'string') throw new TypeError('Invalid catalog server');
    }
  }
  return result as RegistryPageData;
}

export function registrationPayload(fields: RegistryRegistration): Record<string, string> {
  const name = fields.name.trim();
  if (!name || !['private','public','team'].includes(fields.visibility)) throw new TypeError('Invalid catalog registration');
  const body: Record<string, string> = { name, visibility: fields.visibility };
  if (fields.visibility === 'team') {
    if (!fields.team_id?.trim()) throw new TypeError('Team ID is required');
    body.team_id = fields.team_id.trim();
  }
  if (fields.api_key?.trim()) body.api_key = fields.api_key.trim();
  return body;
}

export function readRegistrationResult(value: unknown, catalogId: string): 'registered' | 'requires_oauth_config' {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid catalog registration response');
  const result = value as Record<string, unknown>;
  if (result.catalog_id !== catalogId || typeof result.gateway_id !== 'string' || !result.gateway_id.trim() ||
      (result.status !== 'registered' && result.status !== 'requires_oauth_config')) {
    throw new TypeError('Invalid catalog registration response');
  }
  return result.status;
}

/** Never retain a submitted API key in an error shown by the console. */
export function redactRegistrationError(message: string, apiKey?: string): string {
  const secret = apiKey?.trim();
  return secret ? message.split(secret).join('********') : message;
}
