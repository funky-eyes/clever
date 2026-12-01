export type Token = { id: string; name: string; subject: string; permissions: string[]; teams: string[] | null; expires_at: number; is_active: boolean; is_revoked: boolean; suspended?: boolean };
export type TokenValidityUnit = 'minutes' | 'hours' | 'days' | 'years';
export type TokenFields = { name: string; permissions: string; teams?: string; validity: number; validityUnit: TokenValidityUnit };

const secondsPerUnit: Record<TokenValidityUnit, number> = { minutes: 60, hours: 3600, days: 86400, years: 31536000 };

export function readTokens(body: unknown): Token[] {
  if (!body || typeof body !== 'object' || !('tokens' in body) || !Array.isArray(body.tokens)) throw new Error('invalid_token_response');
  return body.tokens.map((entry: unknown) => {
    if (!entry || typeof entry !== 'object') throw new Error('invalid_token_response');
    const v = entry as Record<string, unknown>;
    if (typeof v.id !== 'string' || typeof v.name !== 'string' || typeof v.subject !== 'string' || !Array.isArray(v.permissions) || !v.permissions.every(p => typeof p === 'string') || !(v.teams === null || Array.isArray(v.teams) && v.teams.every(t => typeof t === 'string')) || typeof v.expires_at !== 'number' || !Number.isFinite(v.expires_at) || typeof v.is_active !== 'boolean' || typeof v.is_revoked !== 'boolean' || (v.suspended !== undefined && typeof v.suspended !== 'boolean')) throw new Error('invalid_token_response');
    return v as Token;
  });
}

export function readCallerToken(body: unknown, tokenId: string, team: string | null) {
  const [token] = readTokens({ tokens: [body] });
  const { allowed_model_ids: ids, version } = body as Record<string, unknown>;
  if (token.id !== tokenId || !token.teams ||
      (team === null ? token.teams.length !== 0 : token.teams.length !== 1 || token.teams[0] !== team) ||
      !Array.isArray(ids) || ids.length > 100 || !ids.every(id => typeof id === 'string') ||
      new Set(ids).size !== ids.length || typeof token.suspended !== 'boolean' ||
      typeof version !== 'number' || !Number.isSafeInteger(version) || version < 0) {
    throw new Error('invalid_token_response');
  }
  return { token, ids: ids as string[], version, suspended: token.suspended };
}

export function tokenPayload(fields: TokenFields) {
  const permissions = fields.permissions.split(',').map(s => s.trim()).filter(Boolean);
  if (!permissions.length) throw new Error('permissions_required');
  const teams = (fields.teams ?? '').split(',').map(s => s.trim()).filter(Boolean);
  const multiplier = secondsPerUnit[fields.validityUnit];
  const seconds = fields.validity * multiplier;
  if (!multiplier || !Number.isSafeInteger(fields.validity) || fields.validity < 1 || !Number.isSafeInteger(seconds) || Math.floor(Date.now() / 1000) + seconds > 8_640_000_000_000) throw new Error('invalid_token_validity');
  return { name: fields.name, permissions, teams, expires_in_seconds: seconds };
}
