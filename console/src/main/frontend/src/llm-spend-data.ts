export const currencies = ['USD', 'CNY', 'EUR'] as const;
export type Currency = typeof currencies[number];
export const budgetPeriods = ['day', 'week', 'month', 'quarter'] as const;
export type BudgetPeriod = typeof budgetPeriods[number];
export type Totals = { currency: Currency; estimated: string; held: string; uncertain: string };
export type Budget = Totals & {
  version: number; period: BudgetPeriod; timezone: string; limit: string | null; daily_limit: string | null;
  remaining: string | null; overrun: string | null; period_start_ms?: number; resets_at_ms: number;
};
export type BudgetScope = 'caller' | 'provider' | 'team_member';
export type Enforcement = 'block' | 'warn';
export type ScopedBudget = Budget & {
  scope: BudgetScope; subject_id: string; totals_scope?: 'all_members'; period_start_ms: number; enforcement: Enforcement; thresholds_pct: number[];
};
export type BudgetAlert = {
  id: string; scope: BudgetScope; subject_id: string; threshold_pct: number; currency: Currency;
  period: BudgetPeriod; limit: string; daily_limit: string | null;
  charged: string; period_start_ms: number; resets_at_ms: number; created_at_ms: number;
  status: 'pending' | 'delivered' | 'failed'; attempts: number; next_attempt_at_ms: number;
};

export const configuredAmount = /^[0-9]{1,9}(\.[0-9]{1,6})?$/;
export const isZeroBudgetLimit = (value: unknown) => typeof value === 'string' && /^0+(\.0+)?$/.test(value);
export const validBudgetTimezone = (value: unknown): value is string => typeof value === 'string'
  && value.length <= 64 && /^[A-Za-z0-9_+.-]+(\/[A-Za-z0-9_+.-]+)*$/.test(value);
const reportAmount = /^[0-9]+(\.[0-9]{1,12})?$/;
export const version = (value: number) => Number.isSafeInteger(value) && value >= 0;
const monetary = (value: unknown) => typeof value === 'string' && reportAmount.test(value);
const timestamp = (value: number) => version(value) && value <= 8.64e15;
const threshold = (value: number) => Number.isInteger(value) && value >= 1 && value <= 200;
const subject = (value: unknown, scope: BudgetScope) => typeof value === 'string'
  && value.length <= (scope === 'provider' ? 36 : 64) && /^[A-Za-z0-9_-]+$/.test(value);

export function validTotals(value: Totals) {
  return !!value && currencies.includes(value.currency)
    && [value.estimated, value.held, value.uncertain].every(monetary);
}

export function readBudget(raw: unknown): Budget {
  const value = raw as Budget;
  if (!validTotals(value) || !version(value.version) || !timestamp(value.resets_at_ms)
    || ![value.remaining, value.overrun].every(item => item === null || monetary(item))
    || (value.period_start_ms !== undefined
      && (!timestamp(value.period_start_ms) || value.period_start_ms >= value.resets_at_ms)))
    throw new Error('invalid_llm_budget');
  const legacy = value.period === undefined && value.limit === undefined && value.timezone === undefined;
  const timezone = legacy ? 'UTC' : value.timezone;
  const terms = readBudgetTerms(value, timezone === 'UTC');
  if (!terms || !validBudgetTimezone(timezone)
    || (!legacy && value.period_start_ms === undefined))
    throw new Error('invalid_llm_budget');
  return { ...value, ...terms, timezone };
}

export function readScopedBudget(raw: unknown, scope: BudgetScope, subjectId: string): ScopedBudget {
  const budget = readBudget(raw) as ScopedBudget;
  if (budget.scope !== scope || budget.subject_id !== subjectId || !timestamp(budget.period_start_ms)
    || budget.period_start_ms >= budget.resets_at_ms
    || (budget.enforcement !== 'block' && budget.enforcement !== 'warn')
    || !Array.isArray(budget.thresholds_pct) || budget.thresholds_pct.length > 20
    || !budget.thresholds_pct.every((value, index, list) => threshold(value) && (!index || value > list[index - 1]))
    || (scope === 'team_member' && (budget.enforcement !== 'block' || budget.thresholds_pct.length !== 0
      || budget.remaining !== null || budget.overrun !== null || budget.totals_scope !== 'all_members'))
    || (budget.limit === null && budget.thresholds_pct.length > 0)
    || (isZeroBudgetLimit(budget.limit) && (budget.enforcement !== 'block' || budget.thresholds_pct.length > 0)))
    throw new Error('invalid_llm_scoped_budget');
  return budget;
}

export function parseBudgetThresholds(value: string) {
  if (!value.trim()) return [];
  const parts = value.split(',').map(item => item.trim());
  const thresholds = parts.map(Number);
  if (parts.length > 20 || !parts.every(item => /^[1-9][0-9]{0,2}$/.test(item))
    || !thresholds.every(threshold) || new Set(thresholds).size !== thresholds.length)
    throw new Error('invalid_llm_budget_thresholds');
  return thresholds.sort((a, b) => a - b);
}

export function readBudgetAlerts(raw: unknown): BudgetAlert[] {
  const rows = (raw as { items?: BudgetAlert[] } | null)?.items;
  if (!Array.isArray(rows) || rows.length > 100) throw new Error('invalid_llm_budget_alerts');
  return rows.map(alert => {
    if (!alert || typeof alert.id !== 'string' || alert.id.length === 0 || alert.id.length > 128
      || (alert.scope !== 'caller' && alert.scope !== 'provider') || !subject(alert.subject_id, alert.scope)
      || !threshold(alert.threshold_pct) || !currencies.includes(alert.currency) || !monetary(alert.charged)
      || !timestamp(alert.period_start_ms) || !timestamp(alert.resets_at_ms)
      || alert.period_start_ms >= alert.resets_at_ms || !timestamp(alert.created_at_ms)
      || !['pending', 'delivered', 'failed'].includes(alert.status)
      || !version(alert.attempts) || !timestamp(alert.next_attempt_at_ms))
      throw new Error('invalid_llm_budget_alerts');
    const terms = readBudgetTerms(alert);
    if (!terms || terms.limit === null || isZeroBudgetLimit(terms.limit)) throw new Error('invalid_llm_budget_alerts');
    return { ...alert, period: terms.period, limit: terms.limit };
  });
}

function readBudgetTerms(
  value: { period?: BudgetPeriod; limit?: string | null; daily_limit: string | null }, legacyDailyLimit = true,
) {
  const legacy = value.period === undefined && value.limit === undefined;
  const period = legacy ? 'day' : value.period;
  const limit = legacy ? value.daily_limit : value.limit;
  if (period === undefined || !budgetPeriods.includes(period)
    || (limit !== null && (typeof limit !== 'string' || !monetary(limit))))
    return null;
  if (period === 'day' && legacyDailyLimit ? value.daily_limit !== limit || isZeroBudgetLimit(limit) : value.daily_limit !== null)
    return null;
  return { period, limit };
}

export const maxConditionalBudgets = 32;
export const conditionalBudgetSelectors = { caller_id: 64, model_id: 36, provider_id: 36, provider_account_id: 36, member_id: 36 } as const;
export type ConditionalBudgetSelector = keyof typeof conditionalBudgetSelectors;
export const providerTagConditionPrefix = 'provider_key_tag:';
export const accountTagConditionPrefix = 'provider_account_tag:';
export const callerTagConditionPrefix = 'tag:';
export const modelTagConditionPrefix = 'model_tag:';
const tagPrefixes = [providerTagConditionPrefix, accountTagConditionPrefix, callerTagConditionPrefix, modelTagConditionPrefix] as const;
type TagPrefix = typeof tagPrefixes[number];
export const maxResourceTags = 32;
export const resourceTagKey = /^[a-z][a-z0-9_]{0,62}$/;
export type ResourceTagRow = { key: string; value: string };
export type ConditionalBudgetMatch = Partial<Record<ConditionalBudgetSelector | `${TagPrefix}${string}`, string>>;

export function validResourceTagValue(value: unknown): value is string {
  if (typeof value !== 'string' || value.length === 0 || !value.isWellFormed()) return false;
  return [...value].length <= 128 && !/\p{Cc}|^\p{White_Space}|\p{White_Space}$/u.test(value);
}

export function resourceTagsFromRows(rows: ResourceTagRow[]) {
  const seen = new Set<string>();
  if (rows.length > maxResourceTags || !rows.every(({ key, value }) => {
    if (!resourceTagKey.test(key) || !validResourceTagValue(value) || seen.has(key)) return false;
    seen.add(key);
    return true;
  })) throw new Error('invalid_llm_resource_tags');
  return Object.fromEntries(rows.map(({ key, value }) => [key, value]));
}

export function tagConditionRows(
  match: ConditionalBudgetMatch, prefix: TagPrefix,
): ResourceTagRow[] {
  return Object.entries(match).filter(([key]) => key.startsWith(prefix))
    .map(([key, value]) => ({ key: key.slice(prefix.length), value: value! }));
}

export function providerTagRows(match: ConditionalBudgetMatch): ResourceTagRow[] {
  return tagConditionRows(match, providerTagConditionPrefix);
}
export type ConditionalBudget = Omit<Budget, 'daily_limit' | 'period_start_ms'> & {
  id: string; period_start_ms: number; match: ConditionalBudgetMatch;
};

export function validConditionalBudgetMatch(raw: unknown): raw is ConditionalBudgetMatch {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return false;
  const entries = Object.entries(raw);
  return entries.length > 0
    && tagPrefixes.every(prefix => entries.filter(([key]) => key.startsWith(prefix)).length <= maxResourceTags)
    && entries.every(([key, value]) => {
    const prefix = tagPrefixes.find(prefix => key.startsWith(prefix));
    if (prefix) return resourceTagKey.test(key.slice(prefix.length)) && validResourceTagValue(value);
    return Object.hasOwn(conditionalBudgetSelectors, key)
      && typeof value === 'string' && value.length <= conditionalBudgetSelectors[key as ConditionalBudgetSelector]
      && /^[A-Za-z0-9_-]+$/.test(value);
  });
}

export function readConditionalBudgets(raw: unknown): ConditionalBudget[] {
  const items = (raw as { items?: ConditionalBudget[] } | null)?.items;
  const ids = new Set<string>();
  if (!Array.isArray(items) || items.length > maxConditionalBudgets) throw new Error('invalid_llm_conditional_budgets');
  for (const item of items) {
    if (!item || typeof item.id !== 'string' || !/^[a-z0-9-]{36}$/.test(item.id) || ids.has(item.id)
      || !version(item.version) || !validTotals(item) || !validConditionalBudgetMatch(item.match)
      || !budgetPeriods.includes(item.period) || !validBudgetTimezone(item.timezone)
      || !timestamp(item.period_start_ms) || !timestamp(item.resets_at_ms) || item.period_start_ms >= item.resets_at_ms
      || ![item.limit, item.remaining, item.overrun].every(value => value === null || monetary(value)))
      throw new Error('invalid_llm_conditional_budget');
    ids.add(item.id);
  }
  return items;
}
