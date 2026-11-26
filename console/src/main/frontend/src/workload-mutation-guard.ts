type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type State = { epoch: number; pending: boolean; refreshRequired: boolean; review: boolean; acknowledged: boolean };

/** Holds only operation state; API callback identity isolates logins. */
export function createWorkloadMutationGuard() {
  const states = new Map<string, State>();
  let denied = false;
  const deniedPermissions = new Set<string>();
  function state(scope: string): State {
    let value = states.get(scope);
    if (!value) { value = { epoch: 0, pending: false, refreshRequired: false, review: false, acknowledged: false }; states.set(scope, value); }
    return value;
  }
  return {
    denied: () => denied,
    denySession() { denied = true; },
    denyRead(scope: string) { state(scope).epoch++; },
    denyWrite(permission: string) { deniedPermissions.add(permission); },
    writeDenied(permission: string) { return deniedPermissions.has(permission); },
    begin(scope: string, permission: string) {
      const value = state(scope);
      if (denied || deniedPermissions.has(permission) || value.pending || value.refreshRequired || (value.review && !value.acknowledged)) return false;
      value.pending = true; value.epoch++; value.review = false; value.acknowledged = false; return true;
    },
    accepted(scope: string) { const value = state(scope); value.pending = false; value.refreshRequired = true; value.epoch++; },
    unknown(scope: string) {
      const value = state(scope); value.pending = false; value.refreshRequired = true;
      value.review = true; value.acknowledged = false; value.epoch++;
    },
    readStarted(scope: string) { return state(scope).epoch; },
    readFinished(scope: string, epoch: number) {
      const value = state(scope);
      if (denied || value.pending || value.epoch !== epoch) return false;
      value.refreshRequired = false; return true;
    },
    blocked(scope: string) { const value = state(scope); return denied || value.pending || value.refreshRequired; },
    needsReview(scope: string) { return state(scope).review; },
    acknowledged(scope: string) { return state(scope).acknowledged; },
    acknowledge(scope: string, checked: boolean) {
      const value = state(scope);
      if (!denied && !value.pending && !value.refreshRequired) value.acknowledged = checked;
    },
    canWrite(scope: string, permission: string) {
      const value = state(scope);
      return !denied && !deniedPermissions.has(permission) && !value.pending && !value.refreshRequired && (!value.review || value.acknowledged);
    },
  };
}
const guards = new WeakMap<Api, ReturnType<typeof createWorkloadMutationGuard>>();
export function workloadMutationGuard(api: Api) {
  let guard = guards.get(api);
  if (!guard) { guard = createWorkloadMutationGuard(); guards.set(api, guard); }
  return guard;
}
