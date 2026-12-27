import type { Model, ModelCapability, ProviderAdapter } from './llm-data';

export type FallbackOrder = 'registered' | 'cyclic';

export type Backoff = 'fixed' | 'exponential';

export const validBackoff = (value: unknown): value is Backoff | undefined =>
  value === undefined || value === 'fixed' || value === 'exponential';

export const fallbackOrderForSave = (strategy: string, order?: FallbackOrder) =>
  strategy === 'round_robin' ? order ?? 'registered' : null;

export const probePrompts = ['Respond with OK.', 'Respond with OK', 'ping'] as const;
export type BackgroundCheck = {
  interval_seconds: number;
  timeout_seconds: number;
  prompt?: typeof probePrompts[number];
  max_tokens?: number;
  ignore_statuses?: number[];
  stale_after_seconds?: number | null;
};

export const canProbe = (model: Model, adapter?: ProviderAdapter) =>
  model.team_id !== null && !model.catalog_model_id && model.capability === 'chat' && adapter === 'openai' &&
  !model.name.includes('*') && !model.provider_model.includes('*');

const bounded = (value: unknown, min: number, max: number) =>
  typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max;

export type CooldownRules = {
  trigger_statuses?: number[];
  trigger_on_timeout?: boolean;
  trigger_on_transport?: boolean;
  max_retry_after_ms?: number;
};

export const cooldownStatuses = [401, 408, 409, 425, 429, ...Array.from({ length: 100 }, (_, i) => 500 + i)];

export function validCooldown({ trigger_statuses, trigger_on_timeout, trigger_on_transport, max_retry_after_ms }: CooldownRules) {
  return (trigger_on_timeout === undefined || typeof trigger_on_timeout === 'boolean')
    && (trigger_on_transport === undefined || typeof trigger_on_transport === 'boolean')
    && (max_retry_after_ms === undefined || max_retry_after_ms === 0 || bounded(max_retry_after_ms, 250, 600000))
    && (trigger_statuses === undefined || (Array.isArray(trigger_statuses) && trigger_statuses.length <= 16
      && trigger_statuses.every(status => cooldownStatuses.includes(status))
      && new Set(trigger_statuses).size === trigger_statuses.length));
}

export const cooldownFields = (policy?: CooldownRules) => ({
  trigger_statuses: policy?.trigger_statuses ?? [],
  trigger_on_timeout: policy?.trigger_on_timeout ?? true,
  trigger_on_transport: policy?.trigger_on_transport ?? true,
  max_retry_after_ms: policy?.max_retry_after_ms ?? 0,
});

export function cooldownForSave(explicit: boolean, policy?: CooldownRules) {
  const fields = cooldownFields(policy);
  return { ...fields, trigger_statuses: explicit ? fields.trigger_statuses : null };
}

export type ProbeObservation = { last_check_at_ms?: number; last_check_status?: number };

export function validProbeObservation({ last_check_at_ms, last_check_status }: ProbeObservation) {
  if (last_check_at_ms === undefined) return last_check_status === undefined;
  return bounded(last_check_at_ms, 0, 8_640_000_000_000_000) &&
    (last_check_status === undefined || bounded(last_check_status, 100, 999));
}

export function validProbe(check?: BackgroundCheck) {
  if (check === undefined) return true;
  if (!check || Object.keys(check).some(key => !['interval_seconds', 'timeout_seconds', 'prompt', 'max_tokens',
    'ignore_statuses', 'stale_after_seconds'].includes(key))) return false;
  const { interval_seconds, timeout_seconds, prompt, max_tokens, ignore_statuses, stale_after_seconds } = check;
  return bounded(interval_seconds, 5, 3600) && bounded(timeout_seconds, 1, Math.min(interval_seconds, 10)) &&
    (prompt === undefined || probePrompts.includes(prompt)) &&
    (max_tokens === undefined || bounded(max_tokens, 1, 32)) &&
    (stale_after_seconds === undefined || bounded(stale_after_seconds, 1, 10800)) &&
    (ignore_statuses === undefined || (Array.isArray(ignore_statuses) && ignore_statuses.length <= 16 &&
      ignore_statuses.every(status => bounded(status, 300, 599)) &&
      new Set(ignore_statuses).size === ignore_statuses.length));
}

export const probeFields = (check?: BackgroundCheck): BackgroundCheck => ({
  interval_seconds: check?.interval_seconds ?? 60,
  timeout_seconds: check?.timeout_seconds ?? 3,
  prompt: check?.prompt ?? probePrompts[0],
  max_tokens: check?.max_tokens ?? 8,
  ignore_statuses: check?.ignore_statuses ?? [408, 429],
  stale_after_seconds: check?.stale_after_seconds ?? null,
});

export function probeForSave(enabled?: boolean, check?: BackgroundCheck) {
  if (enabled === undefined) return undefined;
  return enabled ? probeFields(check) : null;
}

export function routingControls(capability: ModelCapability) {
  const showTimeouts = !['files', 'batch', 'fine_tuning', 'video', 'realtime', 'fun_asr', 'passthrough'].includes(capability);
  return { showTimeouts, showRoutingOptions: showTimeouts && capability !== 'semantic_classifier' };
}

export type HashSource = { type: 'header' | 'cookie' | 'api_key' | 'client_ip'; name?: string };

const reserved = new Set(['authorization', 'proxy-authorization', 'cookie', 'set-cookie', 'x-api-key', 'api-key',
  'x-vault-tokens', 'x-forwarded-for', 'forwarded']);

export function validHashSources(value: unknown): value is HashSource[] | undefined {
  if (value === undefined) return true;
  if (!Array.isArray(value) || value.length > 8) return false;
  const seen = new Set<string>();
  for (const item of value) {
    if (!item || !['header', 'cookie', 'api_key', 'client_ip'].includes(item.type)) return false;
    if (item.type === 'header' || item.type === 'cookie') {
      if (typeof item.name !== 'string' || !/^[a-zA-Z0-9!#$%&'*+.^_`|~-]{1,64}$/.test(item.name)) return false;
      if (item.type === 'header' && reserved.has(item.name.toLowerCase())) return false;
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
