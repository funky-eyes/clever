/** Audit paging follows AuditApi: count is the number of returned items, not a total. */
export const AUDIT_PAGE_SIZE = 20;
export const auditActions = ['create', 'read', 'update', 'delete', 'execute', 'access', 'export', 'import'] as const;
export type AuditAction = typeof auditActions[number];
export type AuditFilters = { action?: AuditAction; success?: boolean; userId?: string };

export type AuditRecord = {
  id: string;
  timestamp: number;
  action: string;
  resource_type?: string | null;
  resource_id?: string | null;
  resource_name?: string | null;
  user_id?: string | null;
  user_email?: string | null;
  team_id?: string | null;
  request_path?: string | null;
  request_method?: string | null;
  success: boolean;
  requires_review: boolean;
};

type AuditPage = { rows: AuditRecord[]; hasNext: boolean };

export function auditSearchPath(offset: number, filters: AuditFilters = {}): string {
  if (!Number.isSafeInteger(offset) || offset < 0 || offset > 100_000) {
    throw new RangeError('Invalid audit page offset');
  }
  const params = new URLSearchParams({
    limit: String(AUDIT_PAGE_SIZE + 1),
    offset: String(offset),
  });
  if (filters.action) {
    if (!auditActions.includes(filters.action)) throw new RangeError('Invalid audit action');
    params.set('action', filters.action);
  }
  if (filters.success !== undefined) params.set('success', String(filters.success));
  if (filters.userId?.trim()) params.set('user_id', filters.userId.trim());
  return '/audit?' + params.toString();
}

function isRecord(value: unknown): value is AuditRecord {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
  const record = value as Record<string, unknown>;
  return typeof record.id === 'string' && record.id.length > 0
    && typeof record.timestamp === 'number' && Number.isFinite(record.timestamp)
    && typeof record.action === 'string'
    && typeof record.success === 'boolean'
    && typeof record.requires_review === 'boolean';
}

export function readAuditPage(response: unknown): AuditPage {
  if (response === null || typeof response !== 'object' || Array.isArray(response)) {
    throw new TypeError('Invalid audit API response');
  }
  const value = response as Record<string, unknown>;
  if (!Array.isArray(value.items) || value.items.length > AUDIT_PAGE_SIZE + 1
      || !value.items.every(isRecord)) {
    throw new TypeError('Invalid audit API result items');
  }
  // The backend's count is the returned item count, NOT the total count.
  // Overfetch one record to decide if Next should be offered.
  return { rows: value.items.slice(0, AUDIT_PAGE_SIZE), hasNext: value.items.length > AUDIT_PAGE_SIZE };
}
