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
  /** Optional to support older responses: absent means read-only. */
  can_manage_members?: boolean;
};
export type TeamMemberRecord = {
  team_id: string;
  user_id: string;
  username: string;
  email?: string | null;
  role: string;
  joined_at: number;
  /** Server-authenticated, per-member, interactive-only admin handoff capability. */
  can_transfer_admin?: boolean;
};
export type AssignableTeamRole = 'viewer' | 'developer';
function object(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
function optionalText(value: unknown): boolean {
  return value === undefined || value === null || typeof value === 'string';
}
function optionalBoolean(value: unknown): boolean {
  return value === undefined || typeof value === 'boolean';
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
    && optionalText(value.description)
    && optionalBoolean(value.can_manage_members);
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
/** Refresh capability from the authoritative /teams response, or close a team that is no longer visible. */
export function reconcileSelectedTeam(
  selected: TeamRecord | null, visibleTeams: readonly TeamRecord[],
): TeamRecord | null {
  if (!selected) return null;
  return visibleTeams.find(team => team.id === selected.id) ?? null;
}

/** GET /teams/{id}/members returns a bare array, unlike the /teams list envelope. */
export function readTeamMembers(response: unknown, teamId: string): TeamMemberRecord[] {
  if (!Array.isArray(response) || response.length > 50_000 || teamId.length === 0
      || !response.every(row =>
        object(row)
        && row.team_id === teamId
        && typeof row.user_id === 'string' && row.user_id.length > 0
        && typeof row.username === 'string' && row.username.length > 0
        && optionalText(row.email)
        && typeof row.role === 'string' && row.role.length > 0
        && optionalBoolean(row.can_transfer_admin)
        && positiveTime(row.joined_at))) {
    throw new TypeError('Invalid team membership API response');
  }
  return response as TeamMemberRecord[];
}

/** Restrict the administration UI to explicitly reviewed non-admin roles. */
export function addTeamMemberPayload(fields: { identifier: string; role: AssignableTeamRole }) {
  const identifier = fields.identifier.trim();
  if (!identifier || (fields.role !== 'viewer' && fields.role !== 'developer')) {
    throw new TypeError('Invalid team member assignment');
  }
  return { identifier, role: fields.role };
}

/**
 * Dedicated PUT /teams/{id}/members/{user}/role contract.
 * Legacy POST /members is additive; never model it as a permission downgrade.
 */
export function replaceTeamMemberRolePayload(fields: {
  expected_role: AssignableTeamRole;
  role: AssignableTeamRole;
}) {
  if ((fields.expected_role !== 'viewer' && fields.expected_role !== 'developer')
      || (fields.role !== 'viewer' && fields.role !== 'developer')) {
    throw new TypeError('Only ordinary team roles can be replaced');
  }
  return { expected_role: fields.expected_role, role: fields.role };
}

/**
 * POST /teams/{id}/admin-transfer is independent of the ordinary role editor.
 * Only server-authorized interactive administrators may call it.
 */
export function transferTeamAdminPayload(fields: { from_user_id: string; to_user_id: string }) {
  const fromId = fields.from_user_id?.trim();
  const toId = fields.to_user_id?.trim();
  if (!fromId || !toId || fromId === toId || fromId.length > 256 || toId.length > 256) {
    throw new TypeError('Administrator transfer requires two distinct user IDs');
  }
  return { from_user_id: fromId, to_user_id: toId };
}

/** Pending external assignments are identity-provider-scoped; they are not local-user invitations. */
export type PendingExternalMemberRecord = {
  id: string;
  team_id: string;
  issuer: string;
  match_type: 'subject' | 'verified_email';
  subject?: string;
  verified_email?: string;
  role: string;
  created_at: number;
};
export type PendingExternalForm = {
  issuer: string;
  match_type: 'subject' | 'verified_email';
  identifier: string;
  role: AssignableTeamRole;
};

export function readPendingExternalMembers(response: unknown, teamId: string): PendingExternalMemberRecord[] {
  if (!object(response) || !Array.isArray(response.external_members)
      || response.external_members.length > 50_000
      || !Number.isSafeInteger(response.total)
      || response.total !== response.external_members.length || !teamId) {
    throw new TypeError('Invalid pending external membership list');
  }
  for (const row of response.external_members) {
    if (!object(row) || row.team_id !== teamId
        || typeof row.id !== 'string' || !row.id
        || typeof row.issuer !== 'string' || !row.issuer
        || typeof row.role !== 'string' || !row.role
        || !positiveTime(row.created_at)
        || (row.match_type === 'subject'
            ? typeof row.subject !== 'string' || !row.subject || row.verified_email !== undefined
            : row.match_type === 'verified_email'
              ? typeof row.verified_email !== 'string' || !row.verified_email || row.subject !== undefined
              : true)) {
      throw new TypeError('Invalid pending external membership record');
    }
  }
  return response.external_members as PendingExternalMemberRecord[];
}

/** Preserve OIDC subject bytes verbatim, because sub is a case-sensitive opaque identifier. */
export function pendingExternalPayload(fields: PendingExternalForm) {
  const issuer = fields.issuer.trim();
  let url: URL;
  try { url = new URL(issuer); } catch { throw new TypeError('OIDC issuer must be a valid URL'); }
  if (!issuer || issuer.length > 1024 || url.protocol !== 'https:' || !url.hostname
      || url.username || url.password || url.search || url.hash) {
    throw new TypeError('OIDC issuer must be an HTTPS URL without credentials, query or fragment');
  }
  if (fields.role !== 'viewer' && fields.role !== 'developer') {
    throw new TypeError('Only non-administrative roles can be provisioned');
  }
  if (fields.match_type === 'subject') {
    if (!fields.identifier.trim() || fields.identifier.length > 1024) {
      throw new TypeError('OIDC subject is required');
    }
    return { issuer, subject: fields.identifier, role: fields.role };
  }
  if (fields.match_type === 'verified_email') {
    const email = fields.identifier.trim().toLowerCase();
    if (!email || email.length > 512 || !email.includes('@')) {
      throw new TypeError('Verified email must be valid');
    }
    return { issuer, verified_email: email, role: fields.role };
  }
  throw new TypeError('Unknown external match type');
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
