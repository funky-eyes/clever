type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type State = { epoch: number; pending: boolean; uncertain: boolean; needsReview: boolean };

/** Holds no credentials or server data; the API identity changes whenever the login changes. */
export function createWorkloadIssueGuard() {
  const states = new Map<string, State>();
  function state(id: string): State {
    let value = states.get(id);
    if (!value) { value = { epoch: 0, pending: false, uncertain: false, needsReview: false }; states.set(id, value); }
    return value;
  }
  return {
    begin(id: string) {
      const value = state(id);
      if (value.pending || value.uncertain) return false;
      value.epoch++; value.pending = true; value.needsReview = false;
      return true;
    },
    succeeded(id: string) { const value = state(id); value.pending = false; value.epoch++; },
    rejected(id: string) { const value = state(id); value.pending = false; value.epoch++; },
    unknown(id: string) {
      const value = state(id);
      if (value.pending) { value.pending = false; value.uncertain = true; value.needsReview = true; value.epoch++; }
    },
    lost(id: string) {
      const value = state(id);
      value.pending = false; value.uncertain = true; value.needsReview = true; value.epoch++;
    },
    listStarted(id: string) { return state(id).epoch; },
    listLoaded(id: string, epoch: number) {
      const value = state(id);
      if (value.pending || value.epoch !== epoch) return false;
      value.uncertain = false;
      return true;
    },
    blocked(id: string) { const value = state(id); return value.pending || value.uncertain; },
    needsReview(id: string) { return state(id).needsReview; },
  };
}

const guards = new WeakMap<Api, ReturnType<typeof createWorkloadIssueGuard>>();
export function workloadIssueGuard(api: Api) {
  let guard = guards.get(api);
  if (!guard) { guard = createWorkloadIssueGuard(); guards.set(api, guard); }
  return guard;
}
