import type { AuditFilters } from './audit-data';

export type AuditExportCursor = { to: number; after_timestamp: number; after_id: string };
export type AuditExportPage = {
  schema: 'clever.audit.export.v1'; order: 'timestamp_asc_id_asc'; snapshot_to: number;
  items: Array<Record<string, unknown>>; count: number; limit: number; has_more: boolean;
  next_cursor: AuditExportCursor | null;
};

const safeTimestamp = (value: unknown): value is number =>
  typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;

export function auditExportPath(filters: AuditFilters, cursor?: AuditExportCursor): string {
  const params = new URLSearchParams({ limit: '250' });
  if (filters.action) {
    params.set('action', filters.action);
  }
  if (filters.success !== undefined) params.set('success', String(filters.success));
  if (filters.userId?.trim()) params.set('user_id', filters.userId.trim());
  if (cursor) {
    if (!safeTimestamp(cursor.to) || !safeTimestamp(cursor.after_timestamp) ||
        cursor.after_timestamp > cursor.to || !cursor.after_id || cursor.after_id.length > 64) {
      throw new TypeError('Invalid audit export cursor');
    }
    params.set('to', String(cursor.to));
    params.set('after_timestamp', String(cursor.after_timestamp));
    params.set('after_id', cursor.after_id);
  }
  return '/audit/export?' + params.toString();
}

/** Reject malformed or inconsistent cursors before downloading or advancing an export. */
export function readAuditExportPage(value: unknown, previous?: AuditExportCursor): AuditExportPage {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid audit export');
  const page = value as Record<string, unknown>;
  if (page.schema !== 'clever.audit.export.v1' || page.order !== 'timestamp_asc_id_asc' ||
      !safeTimestamp(page.snapshot_to) || (previous && page.snapshot_to !== previous.to) ||
      page.limit !== 250 || !Array.isArray(page.items) || page.items.length > 250 ||
      page.count !== page.items.length || typeof page.has_more !== 'boolean') throw new TypeError('Invalid audit export');
  let lastTimestamp = previous?.after_timestamp;
  const ids = new Set<string>();
  for (const item of page.items) {
    if (!item || typeof item !== 'object' || Array.isArray(item) ||
        typeof item.id !== 'string' || !item.id || item.id.length > 64 ||
        !safeTimestamp(item.timestamp) || item.timestamp > page.snapshot_to ||
        typeof item.content_sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(item.content_sha256) ||
        (lastTimestamp !== undefined && item.timestamp < lastTimestamp) || ids.has(item.id) ||
        (previous && item.timestamp === previous.after_timestamp && item.id === previous.after_id)) {
      throw new TypeError('Invalid audit export record');
    }
    lastTimestamp = item.timestamp;
    ids.add(item.id);
  }
  if (page.has_more) {
    const cursor = page.next_cursor as Record<string, unknown> | null;
    const last = page.items.at(-1) as Record<string, unknown> | undefined;
    if (!cursor || typeof cursor !== 'object' || Array.isArray(cursor) || !last ||
        cursor.to !== page.snapshot_to || cursor.after_timestamp !== last.timestamp || cursor.after_id !== last.id ||
        (previous && cursor.after_timestamp === previous.after_timestamp && cursor.after_id === previous.after_id)) {
      throw new TypeError('Invalid audit export cursor');
    }
  } else if (page.next_cursor !== null) throw new TypeError('Invalid audit export cursor');
  return page as AuditExportPage;
}

/** Validate a parsed copy while preserving the response bytes represented by the original UTF-8 text. */
export function readRawAuditExport(value: unknown, previous?: AuditExportCursor): { raw: string; page: AuditExportPage } {
  if (typeof value !== 'string') throw new TypeError('Invalid audit export response');
  return { raw: value, page: readAuditExportPage(JSON.parse(value), previous) };
}
