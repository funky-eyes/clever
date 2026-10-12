/** Strictly validate IdentityAdminApi responses before rendering user/team data. */
export type UserRecord = {
  id: string;
  username: string;
  email?: string | null;
  display_name?: string | null;
  enabled: boolean;
  is_admin: boolean;
  created_at: number;
};
export type TeamRecord = {
  id: string;
  name: string;
  description?: string | null;
  member_count: number;
  created_at: number;
};
function object(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
function optionalText(value: unknown): boolean {
  return value === undefined || value === null || typeof value === 'string';
}
function positiveTime(value: unknown): boolean {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}
function user(value: unknown): value is UserRecord {
  if (!object(value)) return false;
  return typeof value.id === 'string' && value.id.length > 0
    && typeof value.username === 'string' && value.username.length > 0
    && typeof value.enabled === 'boolean'
    && typeof value.is_admin === 'boolean'
    && positiveTime(value.created_at)
    && optionalText(value.email) && optionalText(value.display_name);
}
function team(value: unknown): value is TeamRecord {
  if (!object(value)) return false;
  return typeof value.id === 'string' && value.id.length > 0
    && typeof value.name === 'string' && value.name.length > 0
    && Number.isSafeInteger(value.member_count)
    && typeof value.member_count === 'number' && value.member_count >= 0
    && positiveTime(value.created_at)
    && optionalText(value.description);
}
function readList<T>(response: unknown, field: 'users' | 'teams',
                     validator: (row: unknown) => row is T): T[] {
  if (!object(response)) throw new TypeError('Invalid identity API response');
  const rows = response[field];
  if (!Array.isArray(rows) || rows.length > 50_000
      || !Number.isSafeInteger(response.total)
      || response.total !== rows.length || !rows.every(validator)) {
    throw new TypeError('Invalid identity API list');
  }
  return rows;
}
/** /users requires platform-admin server authorization; do not infer it from the UI. */
export function readUsers(response: unknown): UserRecord[] {
  return readList(response, 'users', user);
}
/** /teams is filtered by server-side team membership; never use a client-side global list. */
export function readTeams(response: unknown): TeamRecord[] {
  return readList(response, 'teams', team);
}
/** No UI-mediated platform-admin grants. Explicit role elevation needs a separate reviewed flow. */
export function newUserPayload(fields: {
  username: string; email?: string; display_name?: string; password: string;
}): { username: string; email?: string; display_name?: string; password: string; is_admin: false } {
  return {
    username: fields.username.trim(),
    ...(fields.email?.trim() ? { email: fields.email.trim() } : {}),
    ...(fields.display_name?.trim() ? { display_name: fields.display_name.trim() } : {}),
    password: fields.password,
    is_admin: false,
  };
}
