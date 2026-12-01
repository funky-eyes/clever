export const currencies = ['USD', 'CNY', 'EUR'] as const;
export type Currency = typeof currencies[number];
export type Totals = { currency: Currency; estimated: string; held: string; uncertain: string };
export type Budget = Totals & {
  version: number; daily_limit: string | null; remaining: string | null; overrun: string | null;
  resets_at_ms: number;
};
export type BudgetScope = 'caller' | 'provider';
export type Enforcement = 'block' | 'warn';
export type ScopedBudget = Budget & {
  scope: BudgetScope; subject_id: string; period_start_ms: number; enforcement: Enforcement; thresholds_pct: number[];
};
export type BudgetAlert = {
  id: string; scope: BudgetScope; subject_id: string; threshold_pct: number; currency: Currency;
  daily_limit: string; charged: string; period_start_ms: number; resets_at_ms: number; created_at_ms: number;
  status: 'pending' | 'delivered' | 'failed'; attempts: number; next_attempt_at_ms: number;
};

export const configuredAmount = /^[0-9]{1,9}(\.[0-9]{1,6})?$/;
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
    || ![value.daily_limit, value.remaining, value.overrun].every(item => item === null || monetary(item)))
    throw new Error('invalid_llm_budget');
  return value;
}

export function readScopedBudget(raw: unknown, scope: BudgetScope, subjectId: string): ScopedBudget {
  const budget = readBudget(raw) as ScopedBudget;
  if (budget.scope !== scope || budget.subject_id !== subjectId || !timestamp(budget.period_start_ms)
    || budget.period_start_ms >= budget.resets_at_ms
    || (budget.enforcement !== 'block' && budget.enforcement !== 'warn')
    || !Array.isArray(budget.thresholds_pct) || budget.thresholds_pct.length > 20
    || !budget.thresholds_pct.every((value, index, list) => threshold(value) && (!index || value > list[index - 1]))
    || (budget.daily_limit === null && budget.thresholds_pct.length > 0))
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
  if (!Array.isArray(rows) || rows.length > 100 || !rows.every(alert =>
    !!alert && typeof alert.id === 'string' && alert.id.length > 0 && alert.id.length <= 128
    && (alert.scope === 'caller' || alert.scope === 'provider') && subject(alert.subject_id, alert.scope)
    && threshold(alert.threshold_pct) && currencies.includes(alert.currency)
    && monetary(alert.daily_limit) && monetary(alert.charged)
    && timestamp(alert.period_start_ms) && timestamp(alert.resets_at_ms)
    && alert.period_start_ms < alert.resets_at_ms && timestamp(alert.created_at_ms)
    && ['pending', 'delivered', 'failed'].includes(alert.status)
    && version(alert.attempts) && timestamp(alert.next_attempt_at_ms)
  )) throw new Error('invalid_llm_budget_alerts');
  return rows;
}
