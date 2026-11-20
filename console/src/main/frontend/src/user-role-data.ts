type Api = (path: string, init?: RequestInit) => Promise<unknown>;
/** The only ordinary global role; this additive operation neither removes nor replaces grants. */
export async function grantPlatformViewer(api: Api, userId: string, signal: AbortSignal,
  validateSessions: (body: unknown) => unknown): Promise<void> {
  if (!userId || userId.length > 256 || signal.aborted) throw new Error('invalid_user');
  // This endpoint accepts only an active local interactive session JWT. Do not infer
  // management rights from the presence of a bearer or a successful /users response.
  const sessions = await api('/auth/sessions', { signal, cache: 'no-store' });
  validateSessions(sessions);
  if (signal.aborted) throw new DOMException('Aborted', 'AbortError');
  await api('/users/' + encodeURIComponent(userId) + '/roles', {
    method: 'POST', signal, cache: 'no-store',
    body: JSON.stringify({ role: 'platform_viewer', scope: 'global' }),
  });
}
