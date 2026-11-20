type SessionStore = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;
const MARKER = 'clever.tool.invoke.pending';
function sessionStore(): SessionStore | null {
  try { return typeof sessionStorage === 'undefined' ? null : sessionStorage; } catch { return null; }
}

/** Only a boolean marker is stored; no Tool ID, request data or credentials are persisted. */
export function createToolInvokeGuard(storage: SessionStore | null = sessionStore()) {
  let epoch = 0;
  let pending: number | null = null;
  let uncertain = false;
  let available = storage !== null;
  try { if (storage) uncertain = storage.getItem(MARKER) !== null; } catch { available = false; }
  function clear() {
    try {
      if (!storage) throw new Error();
      storage.removeItem(MARKER);
      if (storage.getItem(MARKER) !== null) throw new Error();
      uncertain = false;
      return true;
    } catch { available = false; uncertain = true; return false; }
  }
  return {
    begin(): number | null {
      if (!available || !storage || pending !== null || uncertain) return null;
      try {
        storage.setItem(MARKER, 'true');
        if (storage.getItem(MARKER) !== 'true') throw new Error();
      } catch { available = false; uncertain = true; return null; }
      pending = ++epoch;
      return pending;
    },
    succeeded(ticket: number) { if (pending === ticket) { pending = null; clear(); } },
    unknown(ticket: number) { if (pending === ticket) { pending = null; uncertain = true; } },
    blocked() { return !available || pending !== null || uncertain; },
    needsReview() { return uncertain; },
    storageAvailable() { return available; },
    acknowledge() { return available && pending === null && uncertain && clear(); },
  };
}

// A page transition, identity change or reload in this tab cannot silently clear an unresolved call.
export const toolInvokeGuard = createToolInvokeGuard();
