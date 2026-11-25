import type { CatalogEntry } from './catalog-data';

export type ServerVisibility = 'public' | 'team' | 'private';
export type ServerRecord = {
  id: string; name: string; description: string | null; icon: string | null; tags: string[];
  enabled: boolean; visibility: ServerVisibility; team_id: string | null; version: number; incarnation?: string;
  associated_tools: string[]; associated_resources: string[]; associated_prompts: string[];
  associated_a2a_agents: string[]; associated_grpc_services: string[];
};
export type ServerForm = {
  name: string; description?: string; icon?: string; tags?: string; enabled: boolean;
  visibility: ServerVisibility; team_id?: string;
  associated_tools?: string[]; associated_resources?: string[]; associated_prompts?: string[];
  associated_a2a_agents?: string[]; associated_grpc_services?: string[];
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
  else for (const field of associations) payload[field] = form[field] ?? [];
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
    // A legacy server may not provide an incarnation. Keep list/edit available but
    // strip malformed values so they cannot be used as a deletion precondition.
    const incarnation = validIncarnation(item.incarnation)
      ? item.incarnation.toLowerCase() : undefined;
    return { ...item, incarnation } as ServerRecord;
  });
}

const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
function validIncarnation(value: unknown): value is string {
  return typeof value === 'string' && value.length === 36 && uuidPattern.test(value);
}

/** Never fall back to the legacy version-only DELETE on an old backend. */
export function safeServerDeletePath(server: Pick<ServerRecord, 'id' | 'version' | 'incarnation'>): string {
  if (typeof server.id !== 'string' || !server.id || !Number.isSafeInteger(server.version) || server.version < 0
      || !validIncarnation(server.incarnation))
    throw new TypeError('Server cannot be safely deleted');
  return `/servers/${encodeURIComponent(server.id)}/safe?expected_version=${server.version}&expected_incarnation=${server.incarnation.toLowerCase()}`;
}

export function canSafelyDeleteServer(server: Pick<ServerRecord, 'incarnation'>): boolean {
  return validIncarnation(server.incarnation);
}

export type AssociationKind = 'tool' | 'resource' | 'prompt' | 'a2a' | 'grpc';
export type AssociationOperation = 'add' | 'remove';
export type AssociationCandidate = { id: string; label: string };
export function catalogAssociationOptions(entries: CatalogEntry[], source: string | undefined, visibleIds: string[], operation: AssociationOperation) {
  return entries.filter(item => (item.gateway_id ?? '__local__') === source &&
    (operation === 'add' ? item.enabled && !visibleIds.includes(item.id) : visibleIds.includes(item.id)))
    .map(item => ({ value: item.id, label: `${item.name} (${item.id})` }));
}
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
  return Object.hasOwn(associationKinds, type);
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
