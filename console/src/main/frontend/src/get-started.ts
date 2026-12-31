import { isApiHttpErrorStatus } from './api-error.ts';
import { readCatalog } from './catalog-data.ts';
import { readGateways } from './gateway-data.ts';
import { readTeams } from './identity-data.ts';
import { registryPage, type LlmApi } from './llm-data.ts';

const preference = 'clever.console.started';

export function initialSection(storage?: Pick<Storage, 'getItem'>): 'start' | 'gateways' {
  try { return (storage ?? window.localStorage).getItem(preference) === '1' ? 'gateways' : 'start'; }
  catch { return 'start'; }
}

export function rememberStart(storage?: Pick<Storage, 'setItem'>) {
  try { (storage ?? window.localStorage).setItem(preference, '1'); }
  catch { /* Navigation still works with storage disabled. */ }
}

// A readable list only enables navigation. Destination pages recheck their own permissions.
export async function loadStartOptions(api: LlmApi, signal: AbortSignal) {
  let failed = false;
  async function readable(path: string, parse: (raw: unknown) => unknown) {
    try {
      parse(await api(path, { signal, cache: 'no-store' }));
      return true;
    } catch (cause) {
      if (isApiHttpErrorStatus(cause, 403)) return false;
      failed = true;
      return null;
    }
  }
  async function modelEntry() {
    const platform = await readable('/llm/providers', raw => registryPage('providers', null, raw));
    if (platform) return 'platform' as const;
    if (platform === false && !signal.aborted && await readable('/teams', readTeams)) return 'teams' as const;
    return null;
  }
  const [model, mcp, rest] = await Promise.all([
    modelEntry(), readable('/gateways?limit=1', readGateways), readable('/tools?limit=1', readCatalog),
  ]);
  return { model, mcp: !!mcp, rest: !!rest, failed };
}
