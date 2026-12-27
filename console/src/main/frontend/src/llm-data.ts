export type LlmApi = (path: string, init?: RequestInit) => Promise<unknown>;
export const providerAdapters = ['openai', 'anthropic', 'azure-openai', 'azure-cohere', 'bedrock', 'vertex', 'google', 'typesafe', 'openrouter', 'zhipuai', 'runwayml', 'alibaba', 'alibaba-cn', 'volcengine', 'cohere', 'jina'] as const;
export type ProviderAdapter = typeof providerAdapters[number];
const isProviderAdapter = (value: unknown): value is ProviderAdapter =>
  providerAdapters.some(adapter => value === adapter);
export type Provider = {
  id: string;
  team_id: string | null;
  name: string;
  base_url: string;
  adapter: ProviderAdapter;
  enabled: boolean;
  has_secret: boolean;
  version: number;
  shared?: boolean;
  tags?: Record<string, string>;
};
export type ModelCapability = 'chat' | 'gemini_generate' | 'video' | 'realtime' | 'fun_asr' | 'passthrough' | 'chat_audio_input' | 'chat_audio_output' | 'embeddings' | 'responses' | 'responses_bridge' | 'responses_auto' | 'responses_state' | 'decisions' | 'semantic_classifier' | 'files' | 'batch' | 'fine_tuning' | 'rerank' | 'speech' | 'image_generation' | 'image_editing' | 'transcription' | 'translation' | 'completions';
export const supportsModelCapability = (adapter: ProviderAdapter, capability: ModelCapability): boolean => {
  if (adapter === 'typesafe') return capability === 'semantic_classifier' || capability === 'decisions';
  if (adapter === 'openrouter') return capability === 'decisions';
  if (capability === 'semantic_classifier') return adapter === 'google';
  if (capability === 'fun_asr') return adapter === 'alibaba' || adapter === 'alibaba-cn';
  if (adapter === 'alibaba-cn') return false;
  if (adapter === 'cohere' || adapter === 'jina') return capability === 'rerank';
  if (adapter === 'azure-cohere') return capability === 'rerank' || capability === 'embeddings';
  if (adapter === 'bedrock' && capability === 'rerank') return true;
  const videoAdapter = adapter === 'zhipuai' || adapter === 'runwayml' || adapter === 'alibaba' || adapter === 'volcengine';
  if (capability === 'video' || videoAdapter) return capability === 'video' && videoAdapter;
  if (capability === 'realtime') return adapter === 'openai' || adapter === 'azure-openai';
  if (capability === 'passthrough') return adapter === 'openai';
  if (adapter === 'google') return capability === 'gemini_generate' || capability === 'embeddings';
  if (capability === 'gemini_generate') return adapter === 'openai' || adapter === 'vertex';
  return adapter === 'openai' || capability === 'chat' ||
    ((capability === 'responses_bridge' || capability === 'responses_auto') && (adapter === 'anthropic' || adapter === 'bedrock' ||
      adapter === 'vertex' || adapter === 'azure-openai')) ||
    ((adapter === 'bedrock' || adapter === 'vertex') && capability === 'embeddings') ||
    (adapter === 'azure-openai' && (
      capability === 'decisions' || capability === 'embeddings' || capability === 'responses' ||
      capability === 'chat_audio_input' || capability === 'chat_audio_output' ||
      capability === 'speech' || capability === 'transcription' || capability === 'translation' ||
      capability === 'image_generation' || capability === 'image_editing' || capability === 'files' ||
      capability === 'batch' || capability === 'fine_tuning'
    ));
};
export type AnthropicPromptCache = { ttl: "5m" | "1h"; max_breakpoints: 1 | 2 };
export type Model = {
  id: string;
  team_id: string | null;
  name: string;
  provider_id: string;
  provider_model: string;
  capability: ModelCapability;
  enabled: boolean;
  version: number;
  catalog_model_id?: string;
  anthropic_prompt_cache?: AnthropicPromptCache;
};
export type RegistryRow = Provider | Model;
export type Collection = 'providers' | 'models';
export type RegistryFields = {
  name: string;
  base_url?: string;
  adapter?: ProviderAdapter;
  provider_id?: string;
  provider_model?: string;
  capability?: ModelCapability;
  enabled: boolean;
  secretMode?: 'keep' | 'replace' | 'clear';
  secret?: string;
  tags?: Record<string, string>;
  tagRows?: { key: string; value: string }[];
  promptCacheEnabled?: boolean;
  promptCacheTtl?: AnthropicPromptCache['ttl'];
  promptCacheBreakpoints?: AnthropicPromptCache['max_breakpoints'];
};
export const quotaFields = ['rpm', 'concurrency', 'tpm', 'daily_tokens'] as const;
export type Limits = Record<(typeof quotaFields)[number], string | null>;
export type Policy = Limits & { version: string };
export type NumericReport = Record<string, string | null>;

export function llmPath(team: string) {
  return '/teams/' + encodeURIComponent(team) + '/llm/';
}

function record(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v);
}

function promptCache(value: unknown): value is AnthropicPromptCache {
  return record(value) && (value.ttl === '5m' || value.ttl === '1h') &&
    (value.max_breakpoints === 1 || value.max_breakpoints === 2);
}

export function registryPage(kind: Collection, team: string | null, raw: unknown) {
  if (
    !record(raw) ||
    !Array.isArray(raw.items) ||
    raw.items.length > 100 ||
    !(raw.next === undefined || (typeof raw.next === 'string' && /^[a-f0-9-]{36}$/.test(raw.next)))
  )
    throw new Error('invalid_registry_page');
  const rows: RegistryRow[] = raw.items.map((v) => {
    if (
      !record(v) ||
      v.team_id !== team ||
      typeof v.id !== 'string' ||
      !v.id ||
      typeof v.name !== 'string' ||
      typeof v.enabled !== 'boolean' ||
      typeof v.version !== 'number' ||
      !Number.isSafeInteger(v.version) ||
      v.version < 0
    )
      throw new Error('invalid_registry_row');
    const common = { team_id: team, id: v.id, name: v.name, enabled: v.enabled, version: v.version };
    if (
      kind === 'providers' &&
      typeof v.base_url === 'string' &&
      typeof v.has_secret === 'boolean' &&
      (v.adapter === undefined || isProviderAdapter(v.adapter)) &&
      (v.tags === undefined || (record(v.tags) && Object.keys(v.tags).length <= 32
        && Object.values(v.tags).every(value => typeof value === 'string')))
    )
      return {
        ...common, base_url: v.base_url, has_secret: v.has_secret, adapter: v.adapter ?? 'openai',
        ...(v.shared === true ? { shared: true } : {}),
        ...(v.tags ? { tags: v.tags as Record<string, string> } : {}),
      };
    if (
      kind === 'models' &&
      typeof v.provider_model === 'string' &&
      typeof v.provider_id === 'string' &&
      (v.capability === undefined || v.capability === 'chat' || v.capability === 'gemini_generate' || v.capability === 'video' || v.capability === 'realtime' || v.capability === 'fun_asr' || v.capability === 'passthrough' || v.capability === 'chat_audio_input' || v.capability === 'chat_audio_output' ||
        v.capability === 'embeddings' ||
        v.capability === 'responses' || v.capability === 'responses_bridge' ||
        v.capability === 'responses_auto' || v.capability === 'responses_state' || v.capability === 'decisions' || v.capability === 'semantic_classifier' || v.capability === 'files' || v.capability === 'batch' || v.capability === 'fine_tuning' || v.capability === 'rerank' || v.capability === 'speech' || v.capability === 'image_generation' || v.capability === 'image_editing' || v.capability === 'transcription' || v.capability === 'translation' || v.capability === 'completions') &&
      (v.catalog_model_id === undefined || (team !== null && typeof v.catalog_model_id === 'string' && v.catalog_model_id.length > 0)) &&
      (v.anthropic_prompt_cache === undefined || promptCache(v.anthropic_prompt_cache))
    )
      return {
        ...common, provider_id: v.provider_id, provider_model: v.provider_model, capability: v.capability ?? 'chat',
        ...(v.catalog_model_id ? { catalog_model_id: v.catalog_model_id } : {}),
        ...(v.anthropic_prompt_cache ? { anthropic_prompt_cache: v.anthropic_prompt_cache } : {}),
      };
    throw new Error('invalid_registry_row');
  });
  return {
    rows, next: raw.next as string | undefined, canManage: raw.can_manage === true,
    ...(typeof raw.has_owned_providers === 'boolean' ? { hasOwnedProviders: raw.has_owned_providers } : {}),
  };
}

export function modelTeamPage(raw: unknown) {
  if (
    !record(raw) || !Array.isArray(raw.items) || raw.items.length > 100 ||
    !raw.items.every((id): id is string => typeof id === 'string' && id.length > 0) ||
    !(raw.next === undefined || (typeof raw.next === 'string' && /^[a-f0-9-]{36}$/.test(raw.next)))
  ) throw new Error('invalid_team_grant_page');
  return { items: raw.items, next: raw.next };
}

export function registryPayload(kind: Collection, values: RegistryFields, old?: RegistryRow) {
  const common = { name: values.name, enabled: values.enabled, ...(old ? { version: old.version } : {}) };
  if (kind === 'models') {
    const cache = values.promptCacheEnabled
      ? { anthropic_prompt_cache: { ttl: values.promptCacheTtl ?? '5m', max_breakpoints: values.promptCacheBreakpoints ?? 2 } }
      : values.promptCacheEnabled === false && old && 'anthropic_prompt_cache' in old
        ? { anthropic_prompt_cache: null }
        : {};
    return {
      ...common, provider_model: values.provider_model, provider_id: values.provider_id, capability: values.capability, ...cache,
    };
  }
  const secret =
    values.secretMode === 'replace'
      ? { secret: values.secret }
      : values.secretMode === 'clear'
        ? { secret: null }
        : {};
  return { ...common, base_url: values.base_url, adapter: values.adapter, ...secret,
    ...(values.tags !== undefined ? { tags: values.tags } : {}),
  };
}

// Database BIGINT limits and DECIMAL usage totals must survive JSON parsing without rounding.
function numbers(raw: unknown, numericFields?: readonly string[], unquoted?: readonly string[]): Record<string, unknown> {
  if (typeof raw !== 'string') throw new Error('invalid_llm_response');
  const value = JSON.parse(raw, (key: string, v: unknown, context?: { source?: string }) => {
    if (typeof v === 'string' && unquoted?.includes(key)) throw new Error('invalid_llm_number');
    if (typeof v !== 'number' || (numericFields && !numericFields.includes(key))) return v;
    const digits = context?.source ?? (Number.isSafeInteger(v) ? String(v) : '');
    if (!/^(0|[1-9]\d*)$/.test(digits)) throw new Error('invalid_llm_number');
    return digits;
  });
  if (!record(value)) throw new Error('invalid_llm_response');
  return value;
}
function decimal(v: unknown): v is string {
  return typeof v === 'string' && /^(0|[1-9]\d*)$/.test(v);
}
export function readPolicy(raw: unknown): Policy {
  const p = numbers(raw);
  if (!decimal(p.version) || !quotaFields.every((k) => p[k] === null || decimal(p[k])))
    throw new Error('invalid_llm_quota');
  return p as Policy;
}
export function policyBody(version: string, limits: Partial<Limits>): string {
  if (!decimal(version) || BigInt(version) > 9223372036854775807n) throw new Error('invalid_llm_version');
  const fields = quotaFields.map((k) => {
    const v = limits[k];
    if (v == null || v === '') return JSON.stringify(k) + ':null';
    if (!/^[1-9]\d{0,18}$/.test(v) || BigInt(v) > 9223372036854775807n) throw new Error('invalid_llm_quota');
    return JSON.stringify(k) + ':' + v;
  });
  return '{"version":' + version + ',' + fields.join(',') + '}';
}
export const usageGroups = {
  counts: ['requests', 'attempts', 'first_content_events', 'audio_duration_ms'],
  usage_states: ['pending', 'provider_reported', 'estimated', 'unavailable', 'incomplete'],
  outcomes: ['success', 'client_closed', 'timeout', 'upstream_error', 'shutdown'],
  tokens: ['input', 'output', 'cached', 'cache_creation', 'total'],
} as const;
export const estimatedTokenFields = ['attempts', 'input', 'output', 'total'] as const;
export function readUsage(raw: unknown): NumericReport {
  const parsed = numbers(raw);
  const result: NumericReport = {};
  for (const [name, fields] of Object.entries(usageGroups)) {
    const group = name === 'counts' ? parsed : parsed[name];
    if (!record(group)) throw new Error('invalid_llm_usage');
    for (const key of fields) {
      if ((key === 'estimated' || key === 'audio_duration_ms') && group[key] === undefined) continue;
      const value = key === 'cache_creation' && group[key] === undefined ? null : group[key];
      if (!decimal(value) && !(name === 'tokens' && value === null)) throw new Error('invalid_llm_usage');
      result[key] = value;
    }
  }
  if (parsed.estimated_tokens !== undefined) {
    const estimated = parsed.estimated_tokens;
    if (!record(estimated) || !decimal(estimated.attempts)) throw new Error('invalid_llm_usage');
    result.estimated_attempts = estimated.attempts;
    for (const key of estimatedTokenFields.slice(1)) {
      const value = estimated[key] ?? null;
      if (value !== null && !decimal(value)) throw new Error('invalid_llm_usage');
      result['estimated_' + key] = value;
    }
  }
  return result;
}

export const quotaWindows = ['second', 'minute', 'hour', 'day'] as const;
export const quotaDimensions = ['team', 'member', 'caller', 'model', 'provider', 'provider_key'] as const;
export type QuotaDimension = (typeof quotaDimensions)[number] | `tag:${string}` | `caller_tag:${string}`;
export const quotaConditionKeys = ['team', 'member', 'api_key', 'caller', 'model', 'model_name', 'provider'] as const;
export const quotaOperators = ['==', '~=', 'in', '~~', '~*'] as const;
export type QuotaCondition = {
  dimension: string;
  operator: typeof quotaOperators[number];
  value: string | string[];
  negate?: boolean;
} | {
  logic: 'and' | 'or';
  children: QuotaCondition[];
  negate?: boolean;
};
export const maxQuotaLeaves = 16;
export const maxQuotaDepth = 3;
export const maxQuotaOptions = 64;
export const quotaAllowsRegex = (dimension: string) =>
  dimension === 'provider' || dimension === 'model_name' || /^(?:tag|model_tag|provider_key_tag):[a-z][a-z0-9_]{0,62}$/.test(dimension);
export const maxQuotaDimensions = 8;
export const weekDays = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'] as const;
export type QuotaWindow = (typeof quotaWindows)[number];
export type WeekDay = (typeof weekDays)[number];
type Match = { caller_id?: string; member_id?: string; model_id?: string; provider_id?: string };
const memberId = /^[A-Za-z0-9_-]{1,36}$/;
type Schedule = {
  timezone: string;
  start_time: string;
  end_time: string;
  days_of_week?: WeekDay[];
  dates?: string[];
};
export const quotaMetrics = ['rps', 'rpm', 'rph', 'rpd', 'tpm', 'tpd', 'concurrency'] as const;
type CombinedLimits = Partial<Record<typeof quotaMetrics[number], string>> & {
  window_type?: 'fixed' | 'sliding';
  token_accounting?: 'admission' | 'completion';
  request_accounting?: 'attempt' | 'request' | 'ccr_turn';
};

export function hasRequestLimit(limits?: CombinedLimits): boolean {
  return !!(limits?.rps || limits?.rpm || limits?.rph || limits?.rpd);
}
export type ConditionalQuotaFields = {
  name: string;
  enabled: boolean;
  match?: Match;
  group_by: QuotaDimension[];
  window?: QuotaWindow;
  window_type?: 'fixed' | 'sliding';
  conditions?: QuotaCondition[];
  max_requests?: string;
  limits?: CombinedLimits;
  action?: 'reject';
  schedules?: Schedule[];
};
export type ConditionalQuota = ConditionalQuotaFields & {
  id: string;
  version: string;
  match: Match;
  schedules: Schedule[];
};

const long = (value: unknown): value is string =>
  typeof value === 'string' && /^(0|[1-9][0-9]{0,18})$/.test(value) && BigInt(value) <= 9223372036854775807n;

function quotaGroup(value: unknown): QuotaDimension[] {
  const keys = Array.isArray(value) ? value : [value];
  if (!keys.length || keys.length > maxQuotaDimensions) throw new Error('Invalid quota grouping');
  const groups = keys.map((key) => key === 'api_key' ? 'caller' : key);
  if (new Set(groups).size !== groups.length || !groups.every((key) =>
    typeof key === 'string' && (quotaDimensions.some((fixed) => fixed === key) || /^(?:caller_)?tag:[a-z][a-z0-9_]{0,62}$/.test(key)))) {
    throw new Error('Invalid quota grouping');
  }
  return groups;
}

function quotaRule(fields: ConditionalQuotaFields, editing = false): boolean {
  const { window, window_type: mode, limits, conditions, max_requests: cap, action } = fields;
  if (limits === undefined) {
    if (action !== undefined || !long(cap) || cap === '0' || !quotaWindows.some((w) => w === window)) return false;
    if (mode !== undefined && mode !== 'fixed' && !(mode === 'sliding' && window !== 'second')) return false;
  } else {
    if (window !== undefined || cap !== undefined || mode !== undefined || !record(limits)
        || (action !== undefined && action !== 'reject')) return false;
    let present = false;
    for (const [key, value] of Object.entries(limits)) {
      if (key === 'window_type') {
        if (value !== undefined && value !== 'fixed' && value !== 'sliding') return false;
        continue;
      }
      if (key === 'token_accounting') {
        if (editing && value === undefined) continue;
        if ((value !== 'admission' && value !== 'completion') || (!limits.tpm && !limits.tpd)) return false;
        continue;
      }
      if (key === 'request_accounting') {
        if (editing && value === undefined) continue;
        if ((value !== 'attempt' && value !== 'request' && value !== 'ccr_turn') || !hasRequestLimit(limits)) return false;
        if (value !== 'attempt' && (fields.match?.provider_id || quotaGroup(fields.group_by)
          .some((group) => group === 'provider' || group === 'provider_key' || group.startsWith('tag:')))) return false;
        continue;
      }
      if (!quotaMetrics.some((metric) => metric === key)) return false;
      if (editing && (value === undefined || value === '')) continue;
      if (!long(value) || (key === 'concurrency' && BigInt(value) > 4294967295n)) return false;
      present = true;
    }
    if (!present) return false;
  }
  if (conditions === undefined) return true;
  let leaves = 0;
  const encoder = new TextEncoder();
  const text = (input: unknown, max = 512) =>
    typeof input === 'string' && input.length > 0 && input.length <= max && encoder.encode(input).length <= max;
  function valid(nodes: unknown, depth: number): boolean {
    if (!Array.isArray(nodes) || depth > maxQuotaDepth || nodes.length > maxQuotaLeaves || (!nodes.length && depth > 1)) return false;
    return nodes.every((node) => {
      if (!record(node) || ('negate' in node && typeof node.negate !== 'boolean')) return false;
      if ('logic' in node) {
        return (node.logic === 'and' || node.logic === 'or')
          && Object.keys(node).every((key) => ['logic', 'children', 'negate'].includes(key))
          && valid(node.children, depth + 1);
      }
      const { dimension, operator, value } = node;
      if (++leaves > maxQuotaLeaves || typeof dimension !== 'string'
          || !Object.keys(node).every((key) => ['dimension', 'operator', 'value', 'negate'].includes(key))
          || !quotaOperators.some((op) => op === operator)
          || (!quotaConditionKeys.some((key) => key === dimension) && !quotaAllowsRegex(dimension))) return false;
      const accounting = limits?.request_accounting;
      if ((accounting === 'request' || accounting === 'ccr_turn') && (dimension === 'provider'
          || dimension.startsWith('provider_key_tag:'))) return false;
      if (accounting === 'request' && dimension.startsWith('model_tag:')) return false;
      if (operator === '~~' || operator === '~*') return quotaAllowsRegex(dimension) && text(value, 256);
      const exact = (item: unknown) => {
        if (typeof item !== 'string') return false;
        if (dimension === 'caller' || dimension === 'api_key') return /^[A-Za-z0-9_-]{1,64}$/.test(item);
        if (dimension === 'team' && item === '@platform') return true;
        if (['team', 'member', 'model', 'provider'].includes(dimension)) return memberId.test(item);
        return text(item);
      };
      return operator === 'in'
        ? Array.isArray(value) && value.length > 0 && value.length <= maxQuotaOptions && value.every(exact)
        : exact(value);
    });
  }
  return valid(conditions, 1) && encoder.encode(JSON.stringify(conditions)).length <= 48 * 1024;
}

export function readConditionalQuotas(raw: unknown): ConditionalQuota[] {
  const { items } = numbers(raw, ['max_requests', 'version', ...quotaMetrics], quotaMetrics);
  if (!Array.isArray(items) || !items.every((row) =>
    typeof row?.id === 'string' && typeof row.name === 'string' && typeof row.enabled === 'boolean'
    && long(row.version) && quotaRule(row)
    && record(row.match)
    && Object.keys(row.match).every((key) => ['caller_id', 'member_id', 'model_id', 'provider_id'].includes(key)
      && typeof row.match[key] === 'string' && (key !== 'member_id' || memberId.test(row.match[key])))
    && Array.isArray(row.schedules) && row.schedules.every((schedule: unknown) =>
      record(schedule) && typeof schedule.timezone === 'string'
      && typeof schedule.start_time === 'string' && typeof schedule.end_time === 'string'
      && (Array.isArray(schedule.days_of_week)
        ? schedule.days_of_week.every((value) => weekDays.includes(value)) && schedule.dates === undefined
        : Array.isArray(schedule.dates) && schedule.dates.every((value) => typeof value === 'string')
          && schedule.days_of_week === undefined)))) {
    throw new Error('Invalid quota policies');
  }
  return items.map((row) => ({ ...row, group_by: quotaGroup(row.group_by) }));
}

export function conditionalQuotaBody(fields: ConditionalQuotaFields, version?: string): string {
  if (!quotaRule(fields, true) || (version !== undefined && !long(version))) {
    throw new Error('Invalid quota policy limit or version');
  }
  const schedules = (fields.schedules ?? []).map((schedule) => {
    const { start_time, end_time } = schedule;
    const timezone = schedule.timezone?.trim();
    const weekdays = schedule.days_of_week ?? [];
    const dates = (schedule.dates ?? []).map((date) => date.trim());
    if (!timezone || !/^(?:[01][0-9]|2[0-3]):[0-5][0-9]$/.test(start_time)
        || !/^(?:(?:[01][0-9]|2[0-3]):[0-5][0-9]|24:00)$/.test(end_time)
        || start_time === end_time || Boolean(weekdays.length) === Boolean(dates.length)
        || !dates.every((date) => /^[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(date))) {
      throw new Error('Invalid quota schedule');
    }
    return { timezone, start_time, end_time, ...(weekdays.length ? { days_of_week: weekdays } : { dates }) };
  });
  const member = fields.match?.member_id;
  if (member !== undefined && (typeof member !== 'string' || (member.trim() && !memberId.test(member.trim())))) {
    throw new Error('Invalid quota member');
  }
  const match = Object.fromEntries(Object.entries(fields.match ?? {})
    .filter(([, value]) => typeof value === 'string' && value.trim())
    .map(([key, value]) => [key, value.trim()]));
  const groups = quotaGroup(fields.group_by);
  const values = { name: fields.name.trim(), enabled: fields.enabled, match, group_by: groups.length === 1 ? groups[0] : groups,
    window: fields.window, schedules,
    ...(fields.window_type === 'sliding' ? { window_type: 'sliding' } : {}),
    ...(fields.conditions?.length ? { conditions: fields.conditions } : {}),
  };
  // Only validated digit strings enter numeric JSON positions. Never round through a JS number.
  const { limits } = fields;
  let exactNumbers: string;
  if (limits) {
    const entries = quotaMetrics.filter((key) => limits[key]).map((key) => JSON.stringify(key) + ':' + limits[key]);
    if (limits.window_type === 'sliding') entries.push('"window_type":"sliding"');
    if (limits.token_accounting === 'completion') entries.push('"token_accounting":"completion"');
    if (limits.request_accounting === 'request') entries.push('"request_accounting":"request"');
    if (limits.request_accounting === 'ccr_turn') entries.push('"request_accounting":"ccr_turn"');
    exactNumbers = '"limits":{' + entries.join(',') + '}';
  } else {
    exactNumbers = '"max_requests":' + fields.max_requests;
  }
  if (version !== undefined) exactNumbers += ',"version":' + version;
  return JSON.stringify(values).slice(0, -1) + ',' + exactNumbers + '}';
}
