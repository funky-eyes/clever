export type GrpcService = {
  id: string; name: string; target: string; description: string | null;
  reflection_enabled: boolean; tls_enabled: boolean; tls_cert_path: string | null; tls_key_path: string | null;
  grpc_metadata_configured: boolean; tags: string[]; timeout_ms: number; max_message_bytes: number;
  enabled: boolean; visibility: 'public' | 'private' | 'team'; team_id: string | null;
  reachable: boolean; service_count: number; method_count: number; version: number;
};
export type GrpcFields = {
  name: string; target: string; description?: string; reflection_enabled: boolean; tls_enabled: boolean;
  tls_cert_path?: string; tls_key_path?: string; metadata_json?: string; tags?: string; timeout_ms: number;
  max_message_bytes: number; enabled: boolean; visibility: GrpcService['visibility']; team_id?: string;
};
export function readGrpcServices(value: unknown): GrpcService[] {
  if (!Array.isArray(value) || value.some(entry => {
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) return true;
    const s = entry as Record<string, unknown>;
    return typeof s.id !== 'string' || typeof s.name !== 'string' || typeof s.target !== 'string'
      || !(s.description === null || typeof s.description === 'string')
      || typeof s.reflection_enabled !== 'boolean' || typeof s.tls_enabled !== 'boolean'
      || !(s.tls_cert_path === null || typeof s.tls_cert_path === 'string')
      || !(s.tls_key_path === null || typeof s.tls_key_path === 'string')
      || typeof s.grpc_metadata_configured !== 'boolean' || !Array.isArray(s.tags) || !s.tags.every((v: unknown) => typeof v === 'string')
      || typeof s.timeout_ms !== 'number' || typeof s.max_message_bytes !== 'number'
      || typeof s.enabled !== 'boolean' || !['public', 'private', 'team'].includes(String(s.visibility))
      || !(s.team_id === null || typeof s.team_id === 'string') || typeof s.reachable !== 'boolean'
      || typeof s.method_count !== 'number' || !Number.isSafeInteger(s.version);
  })) throw new Error('invalid_response');
  return value as GrpcService[];
}
export function grpcPayload(fields: GrpcFields, existing?: GrpcService): Record<string, unknown> {
  const cert = fields.tls_cert_path?.trim() || null;
  const key = fields.tls_key_path?.trim() || null;
  if (fields.tls_enabled && key && !cert) throw new Error('tls_invalid');
  const result: Record<string, unknown> = {
    name: fields.name.trim(), target: fields.target.trim(), description: fields.description?.trim() || null,
    reflection_enabled: fields.reflection_enabled, tls_enabled: fields.tls_enabled,
    tls_cert_path: fields.tls_enabled ? cert : null, tls_key_path: fields.tls_enabled ? key : null,
    tags: (fields.tags ?? '').split(',').map(s => s.trim()).filter(Boolean),
    timeout_ms: fields.timeout_ms, max_message_bytes: fields.max_message_bytes, enabled: fields.enabled,
    visibility: fields.visibility, team_id: fields.visibility === 'team' ? fields.team_id?.trim() : null,
  };
  if (existing) result.version = existing.version;
  if (fields.metadata_json?.trim()) {
    let metadata: unknown;
    try { metadata = JSON.parse(fields.metadata_json); } catch { throw new Error('metadata_invalid'); }
    if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata) || Object.entries(metadata).some(([key, value]) => !/^[0-9a-z_.-]+$/.test(key) || key.startsWith('grpc-') || typeof value !== 'string' || value === '********')) throw new Error('metadata_invalid');
    result.grpc_metadata = metadata;
  }
  return result;
}
