import type { Provider } from './llm-data';
import { resourceTagsFromRows, type ResourceTagRow } from './llm-spend-data.ts';

export type AccountSlot = 'primary' | 'secondary';
export type RateLimitReason = 'rate_limited' | 'quota_exhausted';
export type ProviderAccount = {
  id: string | null;
  slot: AccountSlot;
  version: number;
  enabled: boolean;
  hasSecret: boolean;
  needsRotation: boolean;
  cooldownUntil: number | null;
  lastRateLimitAt: number | null;
  rateLimitCount: string | null;
  attempts24h: string | null;
  inputTokens24h: string | null;
  outputTokens24h: string | null;
  lastReason: RateLimitReason | null;
  tags: Record<string, string>;
};

export type ProviderAccounts = {
  providerVersion: number;
  primary: ProviderAccount;
  secondary: ProviderAccount;
};

export type AccountEditorFields = { enabled: boolean; credential?: 'keep' | 'replace'; secret?: string; tagRows?: ResourceTagRow[] };

const metricFields = new Set(['rate_limit_count', 'attempts_24h', 'input_tokens_24h', 'output_tokens_24h']);
const digits = /^(0|[1-9]\d*)$/;
export const maxProviderAccountKeyLength = 8192;

export function supportsProviderAccounts(provider: Provider) {
  return provider.team_id === null && !provider.shared
    && (provider.adapter === 'openai' || provider.adapter === 'anthropic');
}

export function providerAccountsPath(providerId: string) {
  return '/llm/providers/' + encodeURIComponent(providerId) + '/accounts';
}

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function version(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

function time(value: unknown): value is number | null {
  return value === null || version(value) && value <= 8.64e15;
}

function metric(value: unknown): value is string | null {
  return value === null || typeof value === 'string' && digits.test(value);
}

function readAccount(value: unknown, slot: AccountSlot): ProviderAccount {
  if (!record(value) || value.slot !== slot
    || !(value.id === null || typeof value.id === 'string' && value.id.length > 0 && value.id.length <= 64)
    || !version(value.version) || typeof value.enabled !== 'boolean' || typeof value.has_secret !== 'boolean'
    || typeof value.needs_rotation !== 'boolean' || !time(value.cooldown_until_ms) || !time(value.last_rate_limit_at_ms)
    || !metric(value.rate_limit_count) || !metric(value.attempts_24h)
    || !metric(value.input_tokens_24h) || !metric(value.output_tokens_24h)
    || !(value.last_reason === null || value.last_reason === 'rate_limited' || value.last_reason === 'quota_exhausted'))
    throw new Error('invalid_llm_provider_account');
  if (value.tags !== undefined && !record(value.tags)) throw new Error('invalid_llm_provider_account_tags');
  const tagRows = Object.entries(value.tags ?? {}).map(([key, item]) => {
    if (typeof item !== 'string') throw new Error('invalid_llm_provider_account_tags');
    return { key, value: item };
  });
  return {
    tags: resourceTagsFromRows(tagRows),
    id: value.id, slot, version: value.version, enabled: value.enabled, hasSecret: value.has_secret,
    needsRotation: value.needs_rotation, cooldownUntil: value.cooldown_until_ms, lastRateLimitAt: value.last_rate_limit_at_ms,
    rateLimitCount: value.rate_limit_count, attempts24h: value.attempts_24h,
    inputTokens24h: value.input_tokens_24h, outputTokens24h: value.output_tokens_24h, lastReason: value.last_reason,
  };
}

export function readProviderAccounts(raw: unknown, providerId: string): ProviderAccounts {
  if (typeof raw !== 'string') throw new Error('invalid_llm_provider_accounts');
  // Usage totals can exceed JavaScript's safe integer range. Preserve their JSON decimal digits.
  const value: unknown = JSON.parse(raw, (key, item: unknown, context?: { source?: string }) => {
    if (typeof item !== 'number') return item;
    const source = context?.source;
    if (metricFields.has(key)) return source ?? (Number.isSafeInteger(item) ? String(item) : undefined);
    if ((key === 'version' || key === 'provider_version') && source && !digits.test(source))
      throw new Error('invalid_llm_provider_account_version');
    return item;
  });
  if (!record(value) || value.provider_id !== providerId || !version(value.provider_version)
    || !Array.isArray(value.accounts) || value.accounts.length !== 2)
    throw new Error('invalid_llm_provider_accounts');
  const accounts = value.accounts;
  const [primary, secondary] = (['primary', 'secondary'] as const).map((slot) =>
    readAccount(accounts.find((account) => record(account) && account.slot === slot), slot));
  if (primary.id !== providerId || secondary.id === providerId
    || (secondary.id === null && (secondary.version !== 0 || secondary.enabled || secondary.hasSecret || secondary.needsRotation)))
    throw new Error('invalid_llm_provider_accounts');
  return { providerVersion: value.provider_version, primary, secondary };
}

export function validNewProviderAccountKey(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0 && value.length <= maxProviderAccountKeyLength
    && !/[\u0000-\u001f\u007f-\u009f]/.test(value);
}

export function updateSecondaryAccount(record: ProviderAccounts, values: AccountEditorFields) {
  const { secondary, providerVersion } = record;
  const tags = values.tagRows === undefined ? {} : { tags: resourceTagsFromRows(values.tagRows) };
  const replace = secondary.id === null || !secondary.hasSecret || values.credential === 'replace';
  if (typeof values.enabled !== 'boolean' || (replace && !validNewProviderAccountKey(values.secret))
    || (values.enabled && secondary.needsRotation && !replace))
    throw new Error('invalid_llm_provider_account_update');
  return {
    version: secondary.version, provider_version: providerVersion, enabled: values.enabled,
    ...tags,
    ...(replace ? { secret: values.secret } : {}),
  };
}
