export type WorkloadKind = 'agent' | 'application' | 'service_account';
export type Workload = { id: string; name: string; kind: WorkloadKind; permissions: string[]; all_teams: boolean; teams: string[] | null; all_servers: boolean; servers: string[] | null; enabled: boolean; version: number };
export type Credential = { id: string; workload_id: string; name: string; issued_at: number; expires_at: number; revoked_at: number | null };
export type WorkloadForm = { name: string; kind: WorkloadKind; permissions: string[]; all_teams: boolean; teams: string[]; all_servers: boolean; servers: string[]; enabled: boolean };
const strings = (x: unknown): x is string[] => Array.isArray(x) && x.every(v => typeof v === 'string');
export function readWorkloads(value: unknown): Workload[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid workload list');
  return value.map(x => {
    if (!x || typeof x !== 'object' || typeof x.id !== 'string' || typeof x.name !== 'string'
      || !['agent', 'application', 'service_account'].includes(x.kind) || !strings(x.permissions)
      || typeof x.enabled !== 'boolean' || !Number.isSafeInteger(x.version) || x.version < 0
      || typeof x.all_teams !== 'boolean' || (x.all_teams ? x.teams !== null : !strings(x.teams))
      || typeof x.all_servers !== 'boolean' || (x.all_servers ? x.servers !== null : !strings(x.servers))) throw new TypeError('Invalid workload');
    return x as Workload;
  });
}
export function readCredentials(value: unknown): Credential[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid credential list');
  return value.map(x => {
    if (!x || typeof x !== 'object' || typeof x.id !== 'string' || typeof x.workload_id !== 'string' || typeof x.name !== 'string'
      || !Number.isSafeInteger(x.issued_at) || !Number.isSafeInteger(x.expires_at)
      || (x.revoked_at !== null && !Number.isSafeInteger(x.revoked_at))) throw new TypeError('Invalid credential');
    return { id: x.id, workload_id: x.workload_id, name: x.name, issued_at: x.issued_at, expires_at: x.expires_at, revoked_at: x.revoked_at };
  });
}
export function workloadPayload(form: WorkloadForm, version?: number): Record<string, unknown> {
  return { name: form.name.trim(), kind: form.kind, permissions: form.permissions ?? [], enabled: form.enabled,
    ...(form.all_teams ? { all_teams: true } : { all_teams: false, teams: form.teams ?? [] }),
    ...(form.all_servers ? { all_servers: true } : { all_servers: false, servers: form.servers ?? [] }),
    ...(version === undefined ? {} : { version }) };
}
