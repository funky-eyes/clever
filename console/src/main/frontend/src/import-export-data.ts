export const exportTypes = ['gateways', 'servers', 'tools', 'resources', 'prompts', 'roots'] as const;
export const importTypes = [...exportTypes, 'a2a_agents', 'grpc_services'] as const;
export type ConflictStrategy = 'skip' | 'fail' | 'update' | 'rename';
export type Selections = Record<string, string[]>;
export type ImportResult = { import_id: string; status: string; dry_run: boolean; progress: Record<string, number>; errors: string[]; warnings: string[] };

const APPLY_PENDING_KEY = 'clever.import.apply-uncertain';
type ApplyStorage = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;

function sessionStore(): ApplyStorage | null {
  try { return typeof window === 'undefined' ? null : window.sessionStorage; } catch { return null; }
}

/** The marker contains only a boolean, never imported data or credentials. */
export function createImportApplyGuard(storage: ApplyStorage | null = sessionStore()) {
  let next = 0;
  let pending: number | null = null;
  let uncertain = false;
  // Weak keys avoid retaining credential-bearing API callbacks after an identity change.
  let executions = new WeakMap<object, string>();
  let available = storage !== null;
  try { if (storage) uncertain = storage.getItem(APPLY_PENDING_KEY) !== null; } catch { available = false; }
  function clearMarker() {
    try {
      if (!storage) throw new Error();
      storage.removeItem(APPLY_PENDING_KEY);
      if (storage.getItem(APPLY_PENDING_KEY) !== null) throw new Error();
      uncertain = false; executions = new WeakMap();
    } catch { available = false; uncertain = true; }
  }
  return {
    begin() {
      if (!available || pending !== null || uncertain || !storage) return null;
      try {
        storage.setItem(APPLY_PENDING_KEY, 'true');
        if (storage.getItem(APPLY_PENDING_KEY) !== 'true') throw new Error();
      } catch { available = false; uncertain = true; return null; }
      pending = ++next; return pending;
    },
    complete(issue: number) { if (pending === issue) { pending = null; clearMarker(); } },
    running(issue: number, id: string, identity: object) { if (pending === issue) { pending = null; uncertain = true; executions.set(identity, id); } },
    unknown(issue: number) { if (pending === issue) { pending = null; uncertain = true; } },
    acknowledge(identity: object) { if (available && pending === null && uncertain && !executions.has(identity)) clearMarker(); },
    executionId(identity: object) { return executions.get(identity) ?? null; },
    completeFromStatus(value: unknown, identity: object) {
      const executionId = executions.get(identity);
      if (!available || pending !== null || !uncertain || !executionId) return false;
      try {
        const result = readImportResultForMode(value, false);
        if (result.import_id !== executionId || !isTerminalImport(result)) return false;
        if (!hasCompletedAt(value)) return false;
        clearMarker(); return !uncertain;
      } catch { return false; }
    },
    blocked() { return !available || pending !== null || uncertain; },
    needsReview() { return uncertain; },
    storageAvailable() { return available; },
  };
}
export const importApplyGuard = createImportApplyGuard();
const progressFields = ['total', 'processed', 'created', 'updated', 'skipped', 'failed', 'would_create', 'would_update', 'would_skip', 'conflicts'];
const statuses = ['validated', 'failed', 'running', 'completed', 'completed_with_errors'];

export function parseObject(input: string): Record<string, unknown> {
  const result: unknown = JSON.parse(input);
  if (!result || typeof result !== 'object' || Array.isArray(result)) throw new TypeError('Expected object');
  return result as Record<string, unknown>;
}

/** Validate the complete document but keep the original numeric representation for download. */
export function readConfigurationExport(value: unknown): string {
  if (typeof value !== 'string') throw new TypeError('Invalid configuration export');
  parseObject(value);
  return value;
}

/** Embed only a complete validated JSON object, without rounding numbers in its contents. */
export function buildConfigurationImport(
  raw: string, dryRun: boolean, strategy: ConflictStrategy, selection?: Selections,
): string {
  parseObject(raw);
  const remainder = JSON.stringify({ dry_run: dryRun, conflict_strategy: strategy,
    ...(selection ? { selected_entities: selection } : {}) });
  return `{"import_data":${raw},${remainder.slice(1)}`;
}

/** The server treats empty selectors as all entities; reject them in explicit selections. */
export function parseSelections(input: string, allowed: readonly string[]): Selections {
  const value = parseObject(input);
  if (Object.keys(value).length === 0) throw new TypeError('Empty selection');
  const result: Selections = {};
  for (const [key, items] of Object.entries(value)) {
    if (!allowed.includes(key) || !Array.isArray(items) || items.length === 0
      || !items.every(item => typeof item === 'string' && item.trim().length > 0)) throw new TypeError('Invalid selection');
    result[key] = items.map(item => item.trim());
  }
  return result;
}

export function readImportResult(value: unknown): ImportResult {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid import response');
  const result = value as Record<string, unknown>;
  if (typeof result.import_id !== 'string' || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(result.import_id)
    || typeof result.status !== 'string' || !statuses.includes(result.status) || typeof result.dry_run !== 'boolean'
    || !result.progress || typeof result.progress !== 'object' || Array.isArray(result.progress)
    || !Array.isArray(result.errors) || !result.errors.every(x => typeof x === 'string')
    || !Array.isArray(result.warnings) || !result.warnings.every(x => typeof x === 'string')) throw new TypeError('Invalid import response');
  const progress = result.progress as Record<string, unknown>;
  if (!Object.values(progress).every(x => typeof x === 'number' && Number.isSafeInteger(x) && x >= 0)) throw new TypeError('Invalid import progress');
  const safeProgress: Record<string, number> = {};
  for (const key of progressFields) if (typeof progress[key] === 'number') safeProgress[key] = progress[key] as number;
  // Diagnostics can contain caller-supplied configuration. Retain only counts.
  return { import_id: result.import_id, status: result.status, dry_run: result.dry_run,
    progress: safeProgress, errors: result.errors.map(() => ''), warnings: result.warnings.map(() => '') };
}

export function readImportResultForMode(value: unknown, dryRun: boolean): ImportResult {
  const result = readImportResult(value);
  if (result.dry_run !== dryRun || (dryRun ? !['validated', 'failed'].includes(result.status)
    : !['running', 'completed', 'completed_with_errors', 'failed'].includes(result.status))) throw new TypeError('Mismatched import response');
  return result;
}

export function isTerminalImport(result: ImportResult): boolean {
  if (result.dry_run || !['completed', 'completed_with_errors', 'failed'].includes(result.status)) return false;
  const { total, processed, created, updated, skipped, failed } = result.progress;
  if (![total, processed, created, updated, skipped, failed].every(Number.isSafeInteger)) return false;
  if (processed > total || created + updated + skipped > processed) return false;
  return result.status === 'completed' ? failed === 0 : failed > 0;
}

export function hasCompletedAt(value: unknown): boolean {
  if (!value || typeof value !== 'object' || !('completed_at' in value) || typeof value.completed_at !== 'string') return false;
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value.completed_at) && Number.isFinite(Date.parse(value.completed_at));
}
