export type Token = { id: string; name: string; subject: string; permissions: string[]; teams: string[] | null; expires_at: number; is_active: boolean; is_revoked: boolean };
export type TokenFields = { name: string; permissions: string; teams?: string; expires_in_days: number };

export function readTokens(body: unknown): Token[] {
  if (!body || typeof body !== 'object' || !('tokens' in body) || !Array.isArray(body.tokens)) throw new Error('invalid_token_response');
  return body.tokens.map((entry: unknown) => {
    if (!entry || typeof entry !== 'object') throw new Error('invalid_token_response');
    const v = entry as Record<string, unknown>;
    if (typeof v.id !== 'string' || typeof v.name !== 'string' || typeof v.subject !== 'string' || !Array.isArray(v.permissions) || !v.permissions.every(p => typeof p === 'string') || !(v.teams === null || Array.isArray(v.teams) && v.teams.every(t => typeof t === 'string')) || typeof v.expires_at !== 'number' || !Number.isFinite(v.expires_at) || typeof v.is_active !== 'boolean' || typeof v.is_revoked !== 'boolean') throw new Error('invalid_token_response');
    return v as Token;
  });
}

export function tokenPayload(fields: TokenFields) {
  const permissions = fields.permissions.split(',').map(s => s.trim()).filter(Boolean);
  if (!permissions.length) throw new Error('permissions_required');
  const teams = (fields.teams ?? '').split(',').map(s => s.trim()).filter(Boolean);
  return { name: fields.name, permissions, teams, expires_in_days: fields.expires_in_days };
}
