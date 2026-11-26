type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type DomainState = { epoch: number; pending: boolean; refreshRequired: boolean; review: boolean; acknowledged: boolean; writeDenied: boolean };

/** State contains no server response or credentials, and follows the current login callback. */
export function createPluginWriteGuard() {
  const domains = new Map<string, DomainState>();
  let denied = false;
  function state(domain: string): DomainState {
    let value = domains.get(domain);
    if (!value) { value = { epoch: 0, pending: false, refreshRequired: false, review: false, acknowledged: false, writeDenied: false }; domains.set(domain, value); }
    return value;
  }
  return {
    denied: () => denied,
    denySession() { denied = true; },
    denyRead(domain: string) { const value = state(domain); value.refreshRequired = true; value.epoch++; },
    denyWrite(domain: string) { const value = state(domain); value.writeDenied = true; value.refreshRequired = true; value.epoch++; },
    writeDenied(domain: string) { return state(domain).writeDenied; },
    begin(domain: string) {
      const value = state(domain);
      if (denied || value.writeDenied || value.pending || value.refreshRequired || (value.review && !value.acknowledged)) return false;
      value.pending = true; value.epoch++; value.review = false; value.acknowledged = false;
      return true;
    },
    accepted(domain: string) {
      const value = state(domain); value.pending = false; value.refreshRequired = true; value.epoch++;
    },
    unknown(domain: string) {
      const value = state(domain); value.pending = false; value.refreshRequired = true;
      value.review = true; value.acknowledged = false; value.epoch++;
    },
    readStarted(domain: string) { return state(domain).epoch; },
    readFinished(domain: string, epoch: number) {
      const value = state(domain);
      if (denied || value.pending || value.epoch !== epoch) return false;
      value.refreshRequired = false;
      return true;
    },
    blocked(domain: string) { const value = state(domain); return denied || value.pending || value.refreshRequired; },
    needsReview(domain: string) { return state(domain).review; },
    acknowledged(domain: string) { return state(domain).acknowledged; },
    acknowledge(domain: string, value: boolean) {
      const current = state(domain);
      if (!denied && !current.pending && !current.refreshRequired) current.acknowledged = value;
    },
    canWrite(domain: string) {
      const value = state(domain);
      return !denied && !value.writeDenied && !value.pending && !value.refreshRequired && (!value.review || value.acknowledged);
    },
  };
}

const guards = new WeakMap<Api, ReturnType<typeof createPluginWriteGuard>>();
export function pluginWriteGuard(api: Api) {
  let guard = guards.get(api);
  if (!guard) { guard = createPluginWriteGuard(); guards.set(api, guard); }
  return guard;
}
