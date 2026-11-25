export type GrpcService = {
  id: string; name: string; target: string; description: string | null;
  reflection_enabled: boolean; tls_enabled: boolean; tls_cert_path: string | null; tls_key_path: string | null;
  grpc_metadata_configured: boolean; grpc_metadata_names: string[]; tags: string[]; timeout_ms: number; max_message_bytes: number;
  enabled: boolean; visibility: 'public' | 'private' | 'team'; team_id: string | null;
  reachable: boolean; service_count: number; method_count: number; version: number;
};
export type GrpcFields = {
  name: string; target: string; description?: string; reflection_enabled: boolean; tls_enabled: boolean;
  tls_cert_path?: string; tls_key_path?: string; metadata_json?: string;
  metadata_entries?: Array<{ name: string; value: string; original_name?: string }>;
  metadata_removals?: string[]; replace_metadata?: boolean; tags?: string; timeout_ms: number;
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
      || typeof s.grpc_metadata_configured !== 'boolean'
      || (s.grpc_metadata_names !== undefined && (!Array.isArray(s.grpc_metadata_names) || !s.grpc_metadata_names.every((v: unknown) => typeof v === 'string')))
      || !Array.isArray(s.tags) || !s.tags.every((v: unknown) => typeof v === 'string')
      || typeof s.timeout_ms !== 'number' || typeof s.max_message_bytes !== 'number'
      || typeof s.enabled !== 'boolean' || !['public', 'private', 'team'].includes(String(s.visibility))
      || !(s.team_id === null || typeof s.team_id === 'string') || typeof s.reachable !== 'boolean'
      || typeof s.method_count !== 'number' || !Number.isSafeInteger(s.version);
  })) throw new Error('invalid_response');
  return (value as unknown[]).map(item => {
    const entry = item as Record<string, unknown>;
    return { ...entry, grpc_metadata_names: Array.isArray(entry.grpc_metadata_names) ? entry.grpc_metadata_names : [] };
  }) as GrpcService[];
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
  const entries = (fields.metadata_entries ?? []).filter(entry => entry?.name?.trim());
  const patch: Record<string, string> = {};
  const removals = new Set(fields.metadata_removals ?? []);
  const names = new Set<string>();
  for (const entry of entries) {
    const name = entry.name.trim();
    const value = typeof entry.value === 'string' ? entry.value : '';
    const originalName = typeof entry.original_name === 'string' ? entry.original_name : '';
    if (!/^[0-9a-z_.-]{1,128}$/.test(name) || name.startsWith('grpc-') || names.has(name) || value.length > 8192) {
      throw new Error('metadata_invalid');
    }
    names.add(name);
    if (originalName && name === originalName && value === '') continue;
    if (!value && !originalName) throw new Error('metadata_invalid');
    if (!value && originalName && name !== originalName) throw new Error('metadata_invalid');
    if (name.endsWith('-bin')) {
      if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}(?:==)?|[A-Za-z0-9+/]{3}=?)?$/.test(value)) throw new Error('metadata_invalid');
    } else if ([...value].some(char => char.charCodeAt(0) < 0x20 || char.charCodeAt(0) > 0x7e)) {
      throw new Error('metadata_invalid');
    }
    if (originalName && name !== originalName) removals.add(originalName);
    Object.defineProperty(patch, name, { value, enumerable: true, configurable: true, writable: true });
  }
  if (existing) {
    const changed = Object.keys(patch).length > 0 || removals.size > 0;
    if (changed) {
      const effectiveNames = new Set(existing.grpc_metadata_names.filter(name => !removals.has(name)));
      Object.keys(patch).forEach(name => effectiveNames.add(name));
      if (effectiveNames.size > 64) throw new Error('metadata_invalid');
      if (Object.keys(patch).length > 0) result.grpc_metadata_patch = patch;
      if (removals.size > 0) result.grpc_metadata_remove = [...removals];
    }
  } else if (fields.replace_metadata === true || entries.length > 0) {
    if (Object.keys(patch).length > 64) throw new Error('metadata_invalid');
    result.grpc_metadata = patch;
  }
  if (fields.metadata_json?.trim()) {
    let metadata: unknown;
    try { metadata = JSON.parse(fields.metadata_json); } catch { throw new Error('metadata_invalid'); }
    if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata) || Object.entries(metadata).some(([key, value]) => !/^[0-9a-z_.-]+$/.test(key) || key.startsWith('grpc-') || typeof value !== 'string' || value === '********')) throw new Error('metadata_invalid');
    result.grpc_metadata = metadata;
  }
  return result;
}
