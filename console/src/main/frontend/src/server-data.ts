export type ServerVisibility = 'public' | 'team' | 'private';
export type ServerRecord = {
  id: string; name: string; description: string | null; icon: string | null; tags: string[];
  enabled: boolean; visibility: ServerVisibility; team_id: string | null; version: number;
  associated_tools: string[]; associated_resources: string[]; associated_prompts: string[];
  associated_a2a_agents: string[]; associated_grpc_services: string[];
};
export type ServerForm = {
  name: string; description?: string; icon?: string; tags?: string; enabled: boolean;
  visibility: ServerVisibility; team_id?: string;
  associated_tools?: string; associated_resources?: string; associated_prompts?: string;
  associated_a2a_agents?: string; associated_grpc_services?: string;
};
const associations = ['associated_tools', 'associated_resources', 'associated_prompts', 'associated_a2a_agents', 'associated_grpc_services'] as const;

/** Never carry projected, permission-filtered association arrays into an update. */
export function serverPayload(form: ServerForm, version?: number): Record<string, unknown> {
  const split = (value?: string) => (value ?? '').split(/[\n,]/).map(x => x.trim()).filter(Boolean);
  const payload: Record<string, unknown> = {
    name: form.name.trim(), description: form.description?.trim() || null,
    icon: form.icon?.trim() || null, tags: split(form.tags), enabled: form.enabled,
    visibility: form.visibility, team_id: form.visibility === 'team' ? form.team_id?.trim() : null,
  };
  if (version !== undefined) payload.version = version;
  else for (const field of associations) payload[field] = split(form[field]);
  return payload;
}

export function readServers(value: unknown): ServerRecord[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid server list');
  return value.map(item => {
    if (!item || typeof item !== 'object' || typeof item.id !== 'string' || typeof item.name !== 'string'
      || typeof item.enabled !== 'boolean' || !['public', 'team', 'private'].includes(item.visibility)
      || !Number.isSafeInteger(item.version) || item.version < 0
      || !Array.isArray(item.tags) || !item.tags.every((x: unknown) => typeof x === 'string')
      || !associations.every(field => Array.isArray(item[field]) && item[field].every((x: unknown) => typeof x === 'string')))
      throw new TypeError('Invalid server record');
    return item as ServerRecord;
  });
}

export type AssociationKind = 'tool' | 'resource' | 'prompt' | 'a2a' | 'grpc';
export type AssociationOperation = 'add' | 'remove';
export type AssociationCandidate = { id: string; label: string };
export const associationKinds: Record<AssociationKind, keyof Pick<ServerRecord, 'associated_tools' | 'associated_resources' | 'associated_prompts' | 'associated_a2a_agents' | 'associated_grpc_services'>> = {
  tool: 'associated_tools', resource: 'associated_resources', prompt: 'associated_prompts',
  a2a: 'associated_a2a_agents', grpc: 'associated_grpc_services',
};
export const associationListPaths: Record<AssociationKind, string> = {
  tool: '/tools', resource: '/resources', prompt: '/prompts', a2a: '/a2a', grpc: '/grpc',
};

/** Candidate endpoints are already authorization-filtered; don't infer any hidden targets. */
export function readAssociationCandidates(value: unknown): AssociationCandidate[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid candidate list');
  const seen = new Set<string>();
  return value.flatMap((item: unknown) => {
    if (!item || typeof item !== 'object' || Array.isArray(item)) throw new TypeError('Invalid candidate');
    const row = item as Record<string, unknown>;
    if (typeof row.id !== 'string' || !row.id || typeof row.enabled !== 'boolean') throw new TypeError('Invalid candidate');
    const label = typeof row.name === 'string' && row.name ? row.name : typeof row.uri === 'string' ? row.uri : row.id;
    if (!row.enabled || seen.has(row.id)) return [];
    seen.add(row.id);
    return [{ id: row.id, label }];
  });
}

export function associationKindAvailable(type: AssociationKind): boolean {
  return type === 'a2a' || type === 'grpc';
}

/** Send exactly one explicit change and an observed Server version, never the projected set. */
export function associationPayload(type: AssociationKind, operation: AssociationOperation, id: string, version: number) {
  if (!Object.hasOwn(associationKinds, type) || !associationKindAvailable(type) || (operation !== 'add' && operation !== 'remove') ||
      !id.trim() || id !== id.trim() || !Number.isSafeInteger(version) || version < 0) throw new TypeError('Invalid association change');
  return { type, operation, id, version };
}

/** Confirm the mutation advanced exactly one version; malformed successes have an unknown outcome. */
export function validateAssociationResult(value: unknown, serverId: string, previousVersion: number): void {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid association result');
  const result = value as Record<string, unknown>;
  if (result.id !== serverId || !Number.isSafeInteger(result.version) || result.version !== previousVersion + 1)
    throw new TypeError('Invalid association result');
}
