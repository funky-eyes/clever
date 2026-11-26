type Api = (path: string, init?: RequestInit) => Promise<unknown>;

export function isTokenAccessDenied(status: number) { return status === 401 || status === 403; }
export function shouldHandleTokenListFailure(current: boolean, status?: number) {
  return current || (status !== undefined && isTokenAccessDenied(status));
}

// The key is the credential-bound API callback; no token or server response is retained.
// Keep an uncertain submission across page navigation within the same login.
export function createTokenIssueGuard() {
  let pending: number | null = null;
  let next = 0;
  let uncertain = false;
  let review = false;
  return {
    begin() {
      if (pending !== null || uncertain) return null;
      pending = ++next;
      return pending;
    },
    success(issue: number) { if (pending === issue) pending = null; },
    unknown(issue: number) { if (pending === issue) { pending = null; uncertain = true; review = true; } },
    listLoaded() { if (pending === null) uncertain = false; },
    blocked() { return pending !== null || uncertain; },
    needsReview() { return review; },
    reviewed() { if (!pending && !uncertain) review = false; },
  };
}

const guards = new WeakMap<Api, ReturnType<typeof createTokenIssueGuard>>();
export function tokenIssueGuard(api: Api) {
  let guard = guards.get(api);
  if (!guard) { guard = createTokenIssueGuard(); guards.set(api, guard); }
  return guard;
}

/** Do not let an older successful list restore access after a newer denial. */
export function createTokenAccessGuard() {
  let epoch = 0;
  let authorized = false;
  return {
    startRead() { return ++epoch; },
    isCurrent(read: number) { return read === epoch; },
    invalidateReads() { epoch++; },
    deny() { epoch++; authorized = false; },
    loaded(read: number) { if (read !== epoch) return false; authorized = true; return true; },
    canManage() { return authorized; },
  };
}
