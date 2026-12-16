import { useEffect, useRef, useState } from 'react';
import { Alert, AutoComplete, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import type { LlmApi, Model, Provider } from '../llm-data';
import {
  callerTagConditionPrefix, modelTagConditionPrefix, accountTagConditionPrefix, budgetPeriods, conditionalBudgetSelectors, configuredAmount, currencies, maxConditionalBudgets,
  providerTagConditionPrefix, readConditionalBudgets, resourceTagsFromRows, tagConditionRows, validBudgetTimezone,
  validConditionalBudgetMatch, type BudgetPeriod, type ConditionalBudget, type ConditionalBudgetMatch,
  type ConditionalBudgetSelector, type Currency, type ResourceTagRow,
} from '../llm-spend-data';
import { createRequestScope, type RequestScope } from '../request-scope';
import { LlmResourceTagFields } from './LlmResourceTagFields';

type Props = {
  api: LlmApi; t: (key: MessageKey) => string; path: string; manage: boolean;
  models: Model[]; providers: Provider[]; refreshAccess: (reason?: string) => void;
};
type Fields = { match: ConditionalBudgetMatch; tagRows: ResourceTagRow[]; accountTagRows: ResourceTagRow[]; callerTags: ResourceTagRow[]; modelTags: ResourceTagRow[]; enabled: boolean; limit?: string; period: BudgetPeriod; timezone: string; currency: Currency };
const initial: Fields = { match: {}, tagRows: [], accountTagRows: [], callerTags: [], modelTags: [], enabled: true, period: 'day', timezone: 'UTC', currency: 'USD' };
const conditions = [
  ['tagRows', providerTagConditionPrefix, 'llmProviderResourceTag', 'llmResourceTagAdd'],
  ['accountTagRows', accountTagConditionPrefix, 'llmAccountResourceTag', 'llmAccountResourceTagAdd'],
  ['callerTags', callerTagConditionPrefix, 'llmCallerTag', 'llmCallerTagAdd'],
  ['modelTags', modelTagConditionPrefix, 'llmModelTag', 'llmModelTagAdd'],
] as const;
const periods = { day: 'llmBudgetDay', week: 'llmBudgetWeek', month: 'llmBudgetMonth', quarter: 'llmBudgetQuarter' } as const;
const selectors = { caller_id: 'llmCallerId', model_id: 'llmModel', provider_id: 'llmProvider',
  provider_account_id: 'llmAccountId', member_id: 'llmBudgetMember' } as const;

export function LlmConditionalBudgets({ api, t, path, manage, models, providers, refreshAccess }: Props) {
  const [form] = Form.useForm<Fields>();
  const enabled = Form.useWatch('enabled', form);
  const [view, setView] = useState<{ api: LlmApi; path: string; items: ConditionalBudget[] }>();
  const [editing, setEditing] = useState<ConditionalBudget | null>();
  const [revision, setRevision] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<MessageKey>();
  const scopeRef = useRef<RequestScope>(null);
  const submitting = useRef(false);
  const identity = useRef({ api, path });

  useEffect(() => {
    if (identity.current.api !== api || identity.current.path !== path) {
      identity.current = { api, path };
      setError(undefined);
    }
    const scope = createRequestScope(api);
    scopeRef.current = scope;
    setView(undefined);
    setEditing(undefined);
    setBusy(false);
    submitting.current = false;
    void scope.request(path, { cache: 'no-store' })
      .then(raw => {
        if (scope.isActive()) setView({ api, path, items: readConditionalBudgets(raw) });
      })
      .catch(cause => {
        if (scope.isActive()) setError(cause instanceof ApiHttpError && [401, 403].includes(cause.status)
          ? 'llmConditionalBudgetForbidden' : 'llmInvalidResponse');
      });
    return () => scope.dispose();
  }, [api, path, revision]);

  const current = view?.api === api && view.path === path ? view : undefined;
  const canEdit = manage && current !== undefined;

  function reload() {
    setError(undefined);
    setRevision(value => value + 1);
  }

  function open(row: ConditionalBudget | null) {
    setError(undefined);
    form.resetFields();
    form.setFieldsValue(row ? {
      ...row, ...Object.fromEntries(conditions.map(([field, prefix]) => [field, tagConditionRows(row.match, prefix)])),
      enabled: row.limit !== null, limit: row.limit ?? undefined,
    } : initial);
    setEditing(row);
  }

  async function change(row: ConditionalBudget | null, values?: Fields) {
    const scope = scopeRef.current;
    if (!canEdit || !scope?.isActive() || submitting.current || (!row && !values)) return;
    let body: string | undefined;
    if (values) {
      const { enabled, limit, currency, period, timezone } = values;
      const terms = { limit: enabled ? limit : null, currency, period, timezone };
      if (row) body = JSON.stringify({ ...terms, version: row.version });
      else {
        const match: Record<string, string> = {};
        for (const [key, value] of Object.entries(values.match ?? {})) {
          if (typeof value === 'string' && value.trim()) match[key] = value.trim();
        }
        try {
          for (const [field, prefix] of conditions)
            for (const [key, value] of Object.entries(resourceTagsFromRows(values[field] ?? [])))
              match[prefix + key] = value;
        } catch {
          setError('llmResourceTagsInvalid');
          return;
        }
        if (!validConditionalBudgetMatch(match)) {
          setError('llmConditionalBudgetMatchRequired');
          return;
        }
        body = JSON.stringify({ ...terms, match });
      }
    }
    const item = row ? path + '/' + encodeURIComponent(row.id) : path;
    const target = row && !values ? item + '?version=' + row.version : item;
    submitting.current = true;
    setBusy(true);
    setError(undefined);
    try {
      await scope.request(target, { method: values ? (row ? 'PUT' : 'POST') : 'DELETE', body });
      if (scope.isActive()) reload();
    } catch (cause) {
      if (!scope.isActive()) return;
      if (cause instanceof ApiHttpError && [401, 403].includes(cause.status)) {
        setEditing(undefined);
        setView(undefined);
        setError('llmConditionalBudgetForbidden');
        refreshAccess(t('llmConditionalBudgetForbidden'));
      } else if (cause instanceof ApiHttpError && (cause.status === 409 || (row && cause.status === 404))) {
        setEditing(undefined);
        setView(undefined);
        setError('llmSpendConflict');
        setRevision(value => value + 1);
      } else if (cause instanceof ApiHttpError && cause.status === 404) {
        setError('llmConditionalBudgetUnknownTarget');
      } else setError('llmWriteFailed');
    } finally {
      if (scope.isActive()) {
        submitting.current = false;
        setBusy(false);
      }
    }
  }

  function label(key: string, id: string) {
    const catalog = key === 'model_id' ? models : key === 'provider_id' ? providers : [];
    return catalog.find(item => item.id === id)?.name ?? id;
  }

  const fields = Object.keys(selectors) as ConditionalBudgetSelector[];
  const notice = error && <Alert type="error" showIcon title={t(error)} />;
  return <Card title={t('llmConditionalBudgets')} extra={<Space>
    <Button disabled={busy} onClick={reload}>{t('refreshView')}</Button>
    {canEdit && <Button type="primary" disabled={busy || current.items.length >= maxConditionalBudgets} onClick={() => open(null)}>
      {t('llmConditionalBudgetAdd')}
    </Button>}
  </Space>}>
    {editing === undefined && notice}
    {current && <Table size="small" rowKey="id" dataSource={current.items} pagination={{ pageSize: 10 }} scroll={{ x: true }}
      columns={[
        { title: t('llmQuotaPolicyMatch'), render: (_, row) => <Space orientation="vertical" size={0}>
          {fields.map(key => row.match[key] && <span key={key}>{t(selectors[key])} {label(key, row.match[key])}</span>)}
          {conditions.map(([, prefix, title]) => tagConditionRows(row.match, prefix).map(({ key, value }) => (
            <span key={prefix + key}>{t(title)} {key} = {value}</span>
          )))}
        </Space> },
        { title: t('llmBudgetPeriod'), render: (_, row) => <>{t(periods[row.period])} · {row.timezone}</> },
        { title: t('llmConditionalBudgetLimit'), render: (_, row) => row.limit === null ? t('llmOff') : row.limit + ' ' + row.currency },
        { title: t('llmBudgetRemaining'), render: (_, row) => row.remaining ?? '—' },
        { title: t('llmBudgetReset'), render: (_, row) => new Date(row.resets_at_ms).toISOString() },
        { title: t('actions'), render: (_, row) => canEdit && <Space>
          <Button disabled={busy} onClick={() => open(row)}>{t('llmEdit')}</Button>
          <Popconfirm title={t('llmConditionalBudgetDeleteConfirm')} onConfirm={() => change(row)}>
            <Button disabled={busy} danger>{t('llmDelete')}</Button>
          </Popconfirm>
        </Space> },
      ]} />}
    <Modal title={t(editing === null ? 'llmConditionalBudgetAdd' : 'llmConditionalBudgets')}
      open={canEdit && editing !== undefined} okText={t('llmSaveBudget')} cancelText={t('cancel')} confirmLoading={busy}
      onOk={() => form.submit()} onCancel={() => { if (!busy) { setEditing(undefined); setError(undefined); } }} forceRender>
      {editing !== undefined && notice}
      <Form form={form} layout="vertical" disabled={!canEdit || busy}
        onFinish={values => { if (editing !== undefined) void change(editing, values); }}>
        {fields.map(key => {
          const catalog = key === 'model_id' ? models : key === 'provider_id' ? providers : [];
          return <Form.Item key={key} name={['match', key]} label={t(selectors[key])}>
            <AutoComplete disabled={Boolean(editing)} maxLength={conditionalBudgetSelectors[key]}
              options={catalog.map(item => ({ value: item.id, label: item.name }))}
              filterOption={(query, option) => !!option
                && (String(option.label).toLowerCase().includes(query.toLowerCase()) || option.value.includes(query))} />
          </Form.Item>;
        })}
        {conditions.map(([field, , title, addLabel]) => <div key={field}>
          <strong>{t(title)}</strong>
          <LlmResourceTagFields name={field} t={t} readOnly={Boolean(editing)} addLabel={addLabel} />
        </div>)}
        <Form.Item name="enabled" label={t('llmEnabled')} valuePropName="checked"><Switch /></Form.Item>
        <Space wrap align="start">
          <Form.Item name="period" label={t('llmBudgetPeriod')} rules={[{ required: true }]}>
            <Select style={{ minWidth: 155 }} options={budgetPeriods.map(value => ({ value, label: t(periods[value]) }))} />
          </Form.Item>
          <Form.Item name="currency" label={t('llmCurrency')} rules={[{ required: true }]}>
            <Select style={{ width: 88 }} options={currencies.map(value => ({ value, label: value }))} />
          </Form.Item>
        </Space>
        <Form.Item name="timezone" label={t('llmBudgetCalendarTimezone')} rules={[{ validator: async (_, value) => {
          if (!validBudgetTimezone(value)) throw new Error(t('llmBudgetTimezoneInvalid'));
        } }]}>
          <Input maxLength={64} placeholder="America/New_York" />
        </Form.Item>
        {enabled && <Form.Item name="limit" label={t('llmConditionalBudgetLimit')} extra={t('llmBudgetQuarterZero')}
          rules={[{ required: true, pattern: configuredAmount, message: t('llmMoneyFormat') }]}>
          <Input inputMode="decimal" maxLength={16} />
        </Form.Item>}
      </Form>
    </Modal>
  </Card>;
}
