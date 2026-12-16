import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, AutoComplete, Button, Descriptions, Form, Input, Select, Space, Spin, Switch, Table, Typography } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import type { LlmApi, Model, Provider } from '../llm-data';

import {
  budgetPeriods, configuredAmount, currencies, isZeroBudgetLimit, parseBudgetThresholds, readBudget, readBudgetAlerts,
  readScopedBudget, validBudgetTimezone, validTotals, version, type Budget, type BudgetAlert, type BudgetPeriod,
  type BudgetScope, type Currency, type Enforcement, type ScopedBudget, type Totals,
} from '../llm-spend-data';
import { LlmConditionalBudgets } from './LlmConditionalBudgets';

type Props = { api: LlmApi; t: (key: MessageKey) => string; root: string; manage: boolean };
type AccessRefresh = (reason?: string) => void;
type BudgetSubject = { scope: BudgetScope; id: string };
const scopeLabel = { team_member: 'llmPerMember', caller: 'llmBudgetCaller', provider: 'llmProvider' } as const;
const periodLabel = {
  day: 'llmBudgetDay', week: 'llmBudgetWeek', month: 'llmBudgetMonth', quarter: 'llmBudgetQuarter',
} as const;
const enableLabel = {
  day: 'llmBudgetEnable', week: 'llmBudgetEnableWeek', month: 'llmBudgetEnableMonth', quarter: 'llmBudgetEnableQuarter',
} as const;
const limitLabel = {
  day: 'llmBudgetDaily', week: 'llmBudgetWeekLimit', month: 'llmBudgetMonthLimit', quarter: 'llmBudgetQuarterLimit',
} as const;
const alertStatus = { pending: 'llmBudgetPending', delivered: 'llmBudgetDelivered', failed: 'llmBudgetFailed' } as const;
const rates = {
  input_per_million: 'llmPriceInput',
  cached_input_per_million: 'llmPriceCached',
  output_per_million: 'llmPriceOutput',
  audio_per_second: 'llmPriceAudioPerSecond',
  hold: 'llmPriceHold',
} as const;
type Rate = keyof typeof rates;
type Price = { currency: Currency; audio_per_second?: string } & Record<Exclude<Rate, 'audio_per_second'>, string>;
type Pricing = { version: number; price: Price | null };
const priceKeys = Object.keys(rates) as Rate[];
const optionalRates = new Set<Rate>(['cached_input_per_million', 'audio_per_second']);
const currencyOptions = currencies.map(value => ({ value, label: value }));
const browserTimezones = typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('timeZone') : [];
const timezoneOptions = Array.from(new Set(['UTC', ...browserTimezones]), value => ({ value }));
function readPricing(raw: unknown): Pricing {
  const value = raw as Pricing;
  if (!value || !version(value.version)) throw Error();
  const price = value.price;
  if (price !== null && (!price || !currencies.includes(price.currency) || !priceKeys.every(key => {
    const rate = price[key];
    if (key === 'audio_per_second' && rate === undefined) return true;
    return typeof rate === 'string' && configuredAmount.test(rate);
  }))) throw Error();
  return value;
}

function readTotals(raw: unknown): Totals[] {
  const rows = (raw as { estimated_spend?: Totals[] } | null)?.estimated_spend;
  if (!Array.isArray(rows) || rows.length > currencies.length || !rows.every(validTotals)) throw Error();
  return rows;
}

function useSpendRecord<T>({ api, t }: Props, path: string, read: (value: unknown) => T, refreshAccess?: AccessRefresh) {
  const [record, setRecord] = useState<T>();
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const [reloads, setReloads] = useState(0);
  const active = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    active.current = controller;
    setRecord(undefined);
    setSaving(false);
    void api(path, { signal: controller.signal, cache: 'no-store' })
      .then(raw => {
        if (!controller.signal.aborted) setRecord(read(raw));
      })
      .catch(e => {
        if (controller.signal.aborted) return;
        if (e instanceof ApiHttpError && [401, 403].includes(e.status)) refreshAccess?.(e.message);
        setError(e instanceof ApiHttpError ? e.message : t('llmInvalidResponse'));
      });
    return () => controller.abort();
  }, [api, path, read, reloads, t, refreshAccess]);

  function refresh() {
    setError('');
    setReloads(value => value + 1);
  }

  async function save(value: object) {
    const controller = active.current;
    if (!controller || controller.signal.aborted || saving || record === undefined) return;
    setSaving(true);
    setError('');
    try {
      const raw = await api(path, { method: 'PUT', signal: controller.signal, body: JSON.stringify(value) });
      if (!controller.signal.aborted) setRecord(read(raw));
    } catch (e) {
      if (controller.signal.aborted) return;
      if (e instanceof ApiHttpError && e.status === 409) {
        setError(t('llmSpendConflict'));
        setReloads(count => count + 1);
      } else {
        if (e instanceof ApiHttpError && [401, 403, 404].includes(e.status)) {
          setRecord(undefined);
          if (e.status !== 404) refreshAccess?.(e.message);
        }
        setError(e instanceof ApiHttpError ? e.message : t('llmWriteFailed'));
      }
    } finally {
      if (!controller.signal.aborted) setSaving(false);
    }
  }

  return { record, error, saving, refresh, save };
}

function Amounts({ value, t }: { value: Totals; t: Props['t'] }) {
  return <Descriptions size="small" column={{ xs: 1, sm: 3 }} bordered items={[
    { key: 'estimate', label: t('llmSpendEstimated'), children: value.estimated + ' ' + value.currency },
    { key: 'held', label: t('llmSpendHeld'), children: value.held + ' ' + value.currency },
    { key: 'uncertain', label: t('llmSpendUncertain'), children: value.uncertain + ' ' + value.currency },
  ]}/>;
}

function BudgetEditor(props: Props & { subject?: BudgetSubject; refreshAccess?: AccessRefresh }) {
  const { t, root, manage, subject, refreshAccess } = props;
  const scope = subject?.scope;
  const id = subject?.id;
  const path = scope && id ? root + 'budgets/' + scope + '/' + encodeURIComponent(id) : root + 'budget';
  const read = useCallback((raw: unknown): Budget | ScopedBudget =>
    scope && id ? readScopedBudget(raw, scope, id) : readBudget(raw), [scope, id]);
  const { record, error, saving, refresh, save } = useSpendRecord(props, path, read, refreshAccess);
  const [form] = Form.useForm<{
    currency: Currency; enabled: boolean; period: BudgetPeriod; timezone: string; limit: string;
    enforcement: Enforcement; thresholds: string;
  }>();
  const enabled = Form.useWatch('enabled', form);
  const period = Form.useWatch('period', form) ?? 'day';
  const timezone = Form.useWatch('timezone', form) ?? 'UTC';
  const utcDay = period === 'day' && timezone === 'UTC';
  const limitValue = Form.useWatch('limit', form);
  const hardStop = !utcDay && isZeroBudgetLimit(limitValue);
  useLayoutEffect(() => {
    if (record) {
      const scoped = scope ? record as ScopedBudget : undefined;
      form.setFieldsValue({
        currency: record.currency, enabled: record.limit !== null, limit: record.limit ?? '',
        period: record.period, timezone: record.timezone,
        enforcement: scoped?.enforcement ?? 'block', thresholds: scoped?.thresholds_pct.join(', ') ?? '',
      });
    }
  }, [form, record, scope]);

  return <Space orientation="vertical" style={{ width: '100%' }}>
    {!subject && <Typography.Title level={5}>{t('llmTeamBudget')}</Typography.Title>}
    {error && <Alert type="error" title={error} showIcon />}
    {record && <>
      {scope === 'team_member' && <Alert type="info" title={t('llmPerMemberTotals')} showIcon />}
      <Amounts value={record} t={t} />
      <Descriptions size="small" column={{ xs: 1, sm: 3 }} items={[
        { key: 'remaining', label: t('llmBudgetRemaining'), children: record.remaining ?? '—' },
        { key: 'overrun', label: t('llmBudgetOverrun'), children: record.overrun ?? '—' },
        { key: 'reset', label: t('llmBudgetReset'), children: new Date(record.resets_at_ms).toISOString() },
      ]}/>
    </>}
    <Form name={scope ? 'llmScopedBudget' : 'llmTeamBudget'} form={form} layout="vertical"
      disabled={!record || !manage || saving || enabled === undefined} onFinish={value => {
        if (!record || !manage || value.enabled === undefined || (value.enabled && value.limit === undefined)) return;
        const limit = value.enabled ? value.limit : null;
        void save({
          version: record.version, currency: value.currency, limit, period: value.period,
          timezone: value.timezone,
          ...(scope ? {
            enforcement: value.enforcement ?? (record as ScopedBudget).enforcement,
            thresholds_pct: limit !== null && !isZeroBudgetLimit(limit) ? parseBudgetThresholds(value.thresholds ?? '') : [],
          } : {}),
        });
      }}>
      <Space wrap align="start">
        <Form.Item name="enabled" valuePropName="checked"
          label={t(enableLabel[period])}><Switch /></Form.Item>
        <Form.Item name="period" label={t('llmBudgetPeriod')} rules={[{ required: true }]}>
          <Select<BudgetPeriod> style={{ minWidth: 180 }}
            options={budgetPeriods.map(value => ({ value, label: t(periodLabel[value]) }))} />
        </Form.Item>
        <Form.Item name="timezone"
          label={t(period === 'quarter' ? 'llmBudgetTimezone' : 'llmBudgetCalendarTimezone')}
          rules={[{ validator: async (_, raw) => {
            if (!validBudgetTimezone(raw)) throw new Error(t('llmBudgetTimezoneInvalid'));
          }}]}>
          <AutoComplete style={{ minWidth: 210 }} options={timezoneOptions} placeholder="America/New_York"
            filterOption={(search, option) => option?.value.toLowerCase().includes(search.toLowerCase()) ?? false} />
        </Form.Item>
        <Form.Item name="currency" label={t('llmCurrency')} rules={[{ required: true }]}>
          <Select options={currencyOptions} style={{ width: 120 }} />
        </Form.Item>
        {enabled && <Form.Item name="limit" label={t(limitLabel[period])}
          extra={hardStop ? t('llmBudgetQuarterZero') : undefined} dependencies={['period', 'timezone', 'enforcement']}
          rules={[
            { required: true, pattern: configuredAmount, message: t('llmMoneyFormat') },
            { validator: async (_, raw) => {
              if (!isZeroBudgetLimit(raw)) return;
              if (utcDay) throw new Error(t('llmBudgetDailyPositive'));
              if (scope && form.getFieldValue('enforcement') === 'warn') throw new Error(t('llmBudgetZeroBlockOnly'));
            }},
          ]}>
          <Input inputMode="decimal" maxLength={16} />
        </Form.Item>}
        {scope && scope !== 'team_member' && enabled && <>
          <Form.Item name="enforcement" label={t('llmBudgetEnforcement')} rules={[{ required: true }]}>
            <Select style={{ minWidth: 150 }} options={[
              { value: 'block', label: t('llmBudgetBlock') }, { value: 'warn', label: t('llmBudgetWarn') },
            ]}/>
          </Form.Item>
          {!hardStop && <Form.Item name="thresholds" label={t('llmBudgetThresholds')} extra={t('llmBudgetThresholdsHelp')}
            rules={[{ validator: async (_, raw) => {
              try { parseBudgetThresholds(raw ?? ''); }
              catch { throw new Error(t('llmBudgetThresholdsInvalid')); }
            }}]}>
            <Input maxLength={99} placeholder="80, 100" />
          </Form.Item>}
        </>}
      </Space>
      {manage && <Button type="primary" htmlType="submit" loading={saving} aria-label={t('llmSaveBudget')}>
        {t('llmSaveBudget')}
      </Button>}
    </Form>
    <Button onClick={refresh} disabled={saving}>{t('refreshView')}</Button>
  </Space>;
}

function ScopedBudgets(props: Props & { team: string; providers: Provider[]; refreshAccess: AccessRefresh }) {
  const { t, providers } = props;
  const [scope, setScope] = useState<BudgetScope>('provider');
  const [id, setId] = useState('');
  const [caller, setCaller] = useState('');
  return <Space orientation="vertical" style={{ width: '100%' }}>
    <Typography.Title level={5}>{t('llmScopedBudgets')}</Typography.Title>
    <Space wrap>
      <Select<BudgetScope> value={scope} aria-label={t('llmBudgetScope')} style={{ minWidth: 150 }}
        options={[
          { value: 'provider', label: t('llmProvider') }, { value: 'caller', label: t('llmBudgetCaller') },
          { value: 'team_member', label: t('llmPerMember') },
        ]} onChange={value => { setScope(value); setId(''); setCaller(''); }} />
      {scope === 'provider' ? (
        <Select aria-label={t('llmBudgetProvider')} placeholder={t('llmProvider')} style={{ minWidth: 200 }}
          showSearch={{ optionFilterProp: 'label' }} value={id || undefined}
          options={providers.map(item => ({ value: item.id, label: item.name }))} onChange={setId} />
      ) : scope === 'caller' && (
        <Input.Search aria-label={t('llmCallerId')} placeholder={t('llmCallerId')} value={caller}
          maxLength={64} enterButton={t('llmLoad')} onSearch={value => setId(value.trim())}
          onChange={event => { setCaller(event.target.value); setId(''); }} />
      )}
    </Space>
    {scope === 'team_member'
      ? <BudgetEditor {...props} key={scope + '/' + props.team} subject={{ scope, id: props.team }} />
      : id && <BudgetEditor {...props} key={scope + '/' + id} subject={{ scope, id }} />}
  </Space>;
}

function BudgetAlerts(props: Props & { refreshAccess: AccessRefresh }) {
  const { root, t, refreshAccess } = props;
  const { record, error, refresh } = useSpendRecord(props, root + 'budget-alerts', readBudgetAlerts, refreshAccess);
  return <Space orientation="vertical" style={{ width: '100%' }}>
    <Typography.Title level={5}>{t('llmBudgetAlerts')}</Typography.Title>
    <Button onClick={refresh}>{t('refreshView')}</Button>
    {error && <Alert type="error" title={error} showIcon />}
    <Table<BudgetAlert> rowKey="id" size="small" dataSource={record ?? []} loading={!record && !error}
      pagination={{ pageSize: 10 }} locale={{ emptyText: t('llmBudgetNoAlerts') }} columns={[
        { title: t('llmBudgetScope'), render: (_, row) => <Space orientation="vertical" size={0}>
          <Typography.Text>{t(scopeLabel[row.scope])}</Typography.Text>
          <Typography.Text copyable>{row.subject_id}</Typography.Text>
        </Space> },
        { title: t('llmBudgetThreshold'), render: (_, row) => row.threshold_pct + '%' },
        { title: t('llmBudgetPeriod'), render: (_, row) => t(periodLabel[row.period]) },
        { title: t('llmBudgetReset'), render: (_, row) => new Date(row.resets_at_ms).toISOString() },
        { title: t('llmBudgetCharged'), render: (_, row) => row.charged + ' ' + row.currency },
        { title: t('llmBudgetCreated'), render: (_, row) => new Date(row.created_at_ms).toISOString() },
        { title: t('llmBudgetDelivery'), render: (_, row) => t(alertStatus[row.status]) },
        { title: t('llmAttempts'), dataIndex: 'attempts' },
        { title: t('llmBudgetNextAttempt'), render: (_, row) => row.status === 'pending' && row.next_attempt_at_ms > 0
          ? new Date(row.next_attempt_at_ms).toISOString() : '—' },
      ]} scroll={{ x: 'max-content' }} />
  </Space>;
}

function PriceEditor(props: Props & { path: string }) {
  const { path, t, manage } = props;
  const { record, error, saving, save } = useSpendRecord(props, path, readPricing);
  const [form] = Form.useForm<Partial<Price> & { enabled: boolean }>();
  const enabled = Form.useWatch('enabled', form);
  useEffect(() => {
    if (record) form.setFieldsValue(record.price ? {
      enabled: true, ...record.price, audio_per_second: record.price.audio_per_second ?? '',
    } : {
      enabled: false, currency: 'USD', input_per_million: '', cached_input_per_million: '',
      output_per_million: '', audio_per_second: '', hold: '',
    });
  }, [form, record]);
  return <>
    {error && <Alert type="error" title={error} showIcon />}
    {!record && !error && <Spin />}
    <Form name="llmUpstreamPricing" form={form} layout="vertical" disabled={!record || !manage || saving} onFinish={value => {
      if (!record || !manage) return;
      const { enabled: priceEnabled, ...price } = value;
      void save({ version: record.version, price: priceEnabled
        ? { ...price, cached_input_per_million: price.cached_input_per_million || null,
          audio_per_second: price.audio_per_second || null } : null });
    }}>
      <Form.Item name="enabled" valuePropName="checked" label={t('llmPriceEnable')}><Switch /></Form.Item>
      {enabled && <Space wrap align="start">
        <Form.Item name="currency" label={t('llmCurrency')} rules={[{ required: true }]}>
          <Select options={currencyOptions} style={{ width: 120 }} />
        </Form.Item>
        {priceKeys.map(key => <Form.Item key={key} name={key} label={t(rates[key])}
          rules={[{ required: !optionalRates.has(key), pattern: configuredAmount, message: t('llmMoneyFormat') }]}>
          <Input inputMode="decimal" maxLength={16} />
        </Form.Item>)}
      </Space>}
      {manage && <Button type="primary" htmlType="submit" loading={saving}>{t('llmSavePrice')}</Button>}
    </Form>
  </>;
}

export function LlmSpendPanel(props: Props & { team: string | null; models: Model[]; providers: Provider[]; refreshAccess: AccessRefresh }) {
  const { t, root, team, providers } = props;
  const [provider, setProvider] = useState<string>();
  const [model, setModel] = useState('');
  const [selection, setSelection] = useState('');
  const { record, error, refresh } = useSpendRecord(props, root + 'spend', readTotals);
  return <Space orientation="vertical" size="large" style={{ width: '100%' }}>
    {team !== null && <>
      <BudgetEditor api={props.api} t={t} root={root} manage={props.manage} />
      <ScopedBudgets {...props} team={team} />
      <LlmConditionalBudgets api={props.api} t={t} path={root + 'conditional-budgets'} manage={props.manage}
        models={props.models} providers={providers} refreshAccess={props.refreshAccess} />
      <BudgetAlerts {...props} />
    </>}
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Typography.Title level={5}>{t('llmPriceHeading')}</Typography.Title>
      <Space wrap>
        <Select options={providers.filter(item => !item.shared).map(item => ({ value: item.id, label: item.name }))}
          aria-label={t('llmProvider')} placeholder={t('llmProvider')} style={{ minWidth: 200 }} value={provider}
          onChange={value => { setProvider(value); setModel(''); setSelection(''); }} />
        <Input.Search aria-label={t('llmUpstreamModel')} placeholder={t('llmUpstreamModel')} value={model}
          maxLength={255} disabled={!provider} enterButton={t('llmLoad')}
          onChange={event => { setModel(event.target.value); setSelection(''); }}
          onSearch={value => setSelection(value.trim())}/>
      </Space>
      {provider && selection && <PriceEditor {...props} key={provider + '/' + selection}
        path={root + 'pricing/' + encodeURIComponent(provider) + '?model=' + encodeURIComponent(selection)} />}
    </Space>
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Typography.Title level={5}>{t('llmSpendHistory')}</Typography.Title>
      {error && <Alert type="error" title={error} showIcon />}
      {record?.length === 0 && <Typography.Text>{t('llmSpendEmpty')}</Typography.Text>}
      {record?.map(item => <Amounts key={item.currency} value={item} t={t} />)}
      <Button onClick={refresh}>{t('refreshView')}</Button>
    </Space>
  </Space>;
}
