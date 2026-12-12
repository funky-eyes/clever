import type { ModelCapability } from './llm-data';

export function routingControls(capability: ModelCapability) {
  const showTimeouts = !['files', 'batch', 'fine_tuning', 'video', 'realtime', 'fun_asr', 'passthrough'].includes(capability);
  return { showTimeouts, showRoutingOptions: showTimeouts && capability !== 'semantic_classifier' };
}

export type HashSource = { type: 'header' | 'cookie' | 'api_key' | 'client_ip'; name?: string };

export function validHashSources(value: unknown): value is HashSource[] | undefined {
  if (value === undefined) return true;
  if (!Array.isArray(value) || value.length > 8) return false;
  const seen = new Set<string>();
  for (const item of value) {
    if (!item || !['header', 'cookie', 'api_key', 'client_ip'].includes(item.type)) return false;
    if (item.type === 'header' || item.type === 'cookie') {
      if (typeof item.name !== 'string' || !/^[a-zA-Z0-9!#$%&'*+.^_`|~-]{1,64}$/.test(item.name)) return false;
    } else if (item.name !== undefined) return false;
    const key = item.type + ':' + (item.type === 'header' ? item.name.toLowerCase() : item.name ?? '');
    if (seen.has(key)) return false;
    seen.add(key);
  }
  return true;
}

export const validTargetRetries = (value: unknown) => value === undefined ||
  (typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= 5);

export function savedTargetRetries(
  targets: readonly { provider_id: string; retries?: number | null }[], providerId: string,
) {
  return targets.find(target => target.provider_id === providerId)?.retries ?? null;
}

export const hashSourcesForSave = (sources?: HashSource[]) => sources?.length
  ? sources.map(({ type, name }) => type === 'header' || type === 'cookie' ? { type, name } : { type })
  : null;
