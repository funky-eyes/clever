/** Strict view model for GET /auth/sessions. Session identifiers are not bearer credentials. */
export type ActiveSession = {
  session_id: string;
  issued_at: number;
  expires_at: number;
  current: boolean;
};

function object(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function epochSeconds(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value)
    && value >= 0 && value <= 8_640_000_000_000;
}

/** This endpoint reports a bounded page, so count is NOT a global total. */
export function readActiveSessions(response: unknown): ActiveSession[] {
  if (!object(response) || !Array.isArray(response.sessions)
      || response.sessions.length > 100
      || !Number.isSafeInteger(response.count)
      || response.count !== response.sessions.length) {
    throw new TypeError('Invalid active-session list');
  }
  const ids = new Set<string>();
  for (const row of response.sessions) {
    if (!object(row)
        || typeof row.session_id !== 'string' || !row.session_id
        || row.session_id.length > 256 || ids.has(row.session_id)
        || !epochSeconds(row.issued_at) || !epochSeconds(row.expires_at)
        || row.expires_at <= row.issued_at
        || typeof row.current !== 'boolean') {
      throw new TypeError('Invalid active-session record');
    }
    ids.add(row.session_id);
  }
  return response.sessions as ActiveSession[];
}

/** Deliberately do not display a full identifier in the management table. */
export function shortSessionId(id: string): string {
  if (id.length <= 12) return '••••';
  return id.slice(0, 8) + '…' + id.slice(-4);
}
