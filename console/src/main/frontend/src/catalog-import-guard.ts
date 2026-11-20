const KEY = 'clever.catalog.openapi-import-uncertain';
type Store = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;
function sessionStore(): Store | null {
  try { return typeof window === 'undefined' ? null : window.sessionStorage; } catch { return null; }
}

/** Only a boolean marker is persisted; no OpenAPI specification or credential is stored. */
export function createCatalogImportGuard(storage: Store | null = sessionStore()) {
  let available = storage !== null;
  let uncertain = false;
  let pending: number | null = null;
  let next = 0;
  let epoch = 0;
  let reviewedList = false;
  try { if (storage) uncertain = storage.getItem(KEY) !== null; } catch { available = false; }
  function clear() {
    try {
      if (!storage) throw new Error();
      storage.removeItem(KEY);
      if (storage.getItem(KEY) !== null) throw new Error();
      uncertain = false; reviewedList = false;
    } catch { available = false; uncertain = true; }
  }
  return {
    begin() {
      if (!available || uncertain || pending !== null || !storage) return null;
      try { storage.setItem(KEY, 'true'); if (storage.getItem(KEY) !== 'true') throw new Error(); }
      catch { available = false; uncertain = true; return null; }
      pending = ++next; epoch++; reviewedList = false; return pending;
    },
    complete(issue: number) { if (pending === issue) { pending = null; epoch++; clear(); } },
    unknown(issue: number) { if (pending === issue) { pending = null; epoch++; uncertain = true; reviewedList = false; } },
    readStarted() { return epoch; },
    resetListReview() { epoch++; reviewedList = false; },
    listLoaded(read: number) { if (pending === null && read === epoch) reviewedList = true; },
    acknowledge() { if (available && pending === null && uncertain && reviewedList) clear(); },
    needsReview() { return uncertain; },
    reviewReady() { return reviewedList; },
    blocked() { return !available || uncertain || pending !== null; },
    storageAvailable() { return available; },
  };
}
export const catalogImportGuard = createCatalogImportGuard();

export function readOpenApiImportResult(value: unknown, dryRun: boolean): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid OpenAPI import response');
  const result = value as Record<string, unknown>;
  if (result.dry_run !== dryRun || typeof result.atomic !== 'boolean' || !Array.isArray(result.tools) || !Array.isArray(result.warnings)
      || !result.warnings.every(item => typeof item === 'string')
      || !['created', 'updated', 'skipped', 'disabled'].every(key => Number.isSafeInteger(result[key]) && (result[key] as number) >= 0)) {
    throw new TypeError('Invalid OpenAPI import response');
  }
  const actions = dryRun ? ['would_create', 'would_update', 'skipped'] : ['created', 'updated', 'skipped'];
  if (result.tools.some(item => !item || typeof item !== 'object' || Array.isArray(item)
      || typeof item.id !== 'string' || typeof item.name !== 'string' || typeof item.enabled !== 'boolean'
      || !actions.includes(item.action))) throw new TypeError('Invalid OpenAPI import response');
  if (result.tools.filter(item => item.action === actions[0]).length !== result.created
      || result.tools.filter(item => item.action === actions[1]).length !== result.updated
      || result.tools.filter(item => item.action === actions[2]).length !== result.skipped) {
    throw new TypeError('Invalid OpenAPI import response');
  }
  return result;
}
