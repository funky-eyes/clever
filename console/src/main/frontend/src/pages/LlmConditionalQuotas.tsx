import { useEffect, useRef, useState } from 'react';
import { Alert, AutoComplete, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import {
  conditionalQuotaBody, hasRequestLimit, maxQuotaDimensions, quotaDimensions, quotaMetrics, quotaWindows, readConditionalQuotas, weekDays,
  maxQuotaDepth, maxQuotaLeaves, maxQuotaOptions, quotaAllowsRegex, quotaConditionKeys, quotaOperators, type QuotaCondition,
  type ConditionalQuota, type ConditionalQuotaFields, type LlmApi, type Model, type Provider, type QuotaDimension,
} from '../llm-data';
import { createRequestScope, type RequestScope } from '../request-scope';

type Props = {
  api: LlmApi;
  t: (key: MessageKey) => string;
  path: string;
  models: Model[];
  providers: Provider[];
  manage: boolean;
  refresh: (reason?: string) => void;
};
const windowText = {
  second: 'llmQuotaSecond', minute: 'llmQuotaMinute', hour: 'llmQuotaHour', day: 'llmQuotaDay',
} as const;
const groupText = {
  team: 'llmTeam', member: 'llmBudgetMember', caller: 'llmCallerId', model: 'llmModel',
  provider: 'llmProvider', provider_key: 'llmQuotaProviderKey',
} as const;
const weekdayText = {
  mon: 'llmQuotaMonday', tue: 'llmQuotaTuesday', wed: 'llmQuotaWednesday', thu: 'llmQuotaThursday',
  fri: 'llmQuotaFriday', sat: 'llmQuotaSaturday', sun: 'llmQuotaSunday',
} as const;
const metricText = {
  rps: 'llmQuotaRps', rpm: 'llmRpm', rph: 'llmQuotaRph', rpd: 'llmQuotaRpd',
  tpm: 'llmTpm', tpd: 'llmQuotaTpd', concurrency: 'llmConcurrency',
} as const;
type EditorFields = ConditionalQuotaFields & { combined: boolean };
const initial: EditorFields = {
  name: '', enabled: true, match: {}, group_by: ['team'], window: 'minute', max_requests: '', schedules: [],
  conditions: [], window_type: 'fixed', combined: false,
  limits: { window_type: 'fixed', token_accounting: 'admission', request_accounting: 'attempt' },
};

function countConditions(nodes: QuotaCondition[]): number {
  return nodes.reduce((n, node) => n + ('children' in node ? countConditions(node.children) : 1), 0);
}

const newCondition = (): QuotaCondition => ({ dimension: 'model_name', operator: '==', value: '' });
const dimensions = [...quotaConditionKeys, 'tag:region', 'model_tag:tier', 'provider_key_tag:region']
  .map((value) => ({ value }));

type ConditionEditorProps = Pick<Props, 't'> & {
  value?: QuotaCondition[];
  onChange?: (nodes: QuotaCondition[]) => void;
  editable: boolean;
};

function ConditionEditor({ value = [], onChange, editable, t }: ConditionEditorProps) {
  const canAdd = countConditions(value) < maxQuotaLeaves;
  function level(nodes: QuotaCondition[], depth: number, change: (next: QuotaCondition[]) => void): React.ReactNode {
    return <Space orientation="vertical" style={{ width: '100%' }}>
      {nodes.map((node, index) => {
        const update = (next: QuotaCondition) => change(nodes.map((old, i) => i === index ? next : old));
        const group = 'children' in node;
        return <Card size="small" key={index}>
          <Space wrap>
            {group ? <Select value={node.logic} aria-label={t('llmQuotaLogic')}
              options={[{ value: 'and', label: t('llmQuotaAllOf') }, { value: 'or', label: t('llmQuotaAnyOf') }]}
              onChange={(logic) => update({ ...node, logic })} /> : <>
              <AutoComplete style={{ width: 185 }} options={dimensions} value={node.dimension}
                aria-label={t('llmQuotaDimension')} placeholder={t('llmQuotaDimension')}
                onChange={(dimension) => update({ ...node, dimension })} />
              <Select value={node.operator} aria-label={t('llmQuotaOperator')}
                options={quotaOperators.map((op) => ({ value: op, label: op,
                  disabled: (op === '~~' || op === '~*') && !quotaAllowsRegex(node.dimension) }))}
                onChange={(operator) => {
                  const items = Array.isArray(node.value) ? node.value : node.value ? [node.value] : [];
                  update({ ...node, operator, value: operator === 'in' ? items : items[0] ?? '' });
                }} />
              {Array.isArray(node.value)
                ? <Select mode="tags" aria-label={t('llmQuotaValue')} placeholder={t('llmQuotaValue')}
                    style={{ minWidth: 200 }} value={node.value} maxCount={maxQuotaOptions}
                    onChange={(items) => update({ ...node, value: items })} />
                : <Input aria-label={t('llmQuotaValue')} placeholder={t('llmQuotaValue')} value={node.value}
                    onChange={(event) => update({ ...node, value: event.target.value })} />}
            </>}
            {t('llmQuotaNegate')}
            <Switch aria-label={t('llmQuotaNegate')} checked={node.negate === true}
              onChange={(negate) => update({ ...node, negate })} />
            {editable && <Button danger onClick={() => change(nodes.filter((_, i) => index !== i))}>
              {t('llmDelete')}
            </Button>}
          </Space>
          {group && level(node.children, depth + 1, (children) => update({ ...node, children }))}
        </Card>;
      })}
      {editable && <Space wrap>
        <Button disabled={!canAdd} onClick={() => change([...nodes, newCondition()])}>
          {t('llmQuotaAddCondition')}
        </Button>
        {depth < maxQuotaDepth && <Button disabled={!canAdd} onClick={() =>
          change([...nodes, { logic: 'and', children: [newCondition()] }])}>
          {t('llmQuotaAddGroup')}
        </Button>}
      </Space>}
    </Space>;
  }
  return level(value, 1, (next) => onChange?.(next));
}

export function LlmConditionalQuotas({ api, t, path, manage, models, providers, refresh }: Props) {
  const [form] = Form.useForm<EditorFields>();
  const combined = Form.useWatch('combined', form);
  const watchedLimits = Form.useWatch('limits', form);
  const [view, setView] = useState<{ api: LlmApi; path: string; items: ConditionalQuota[] }>();
  const [editing, setEditing] = useState<ConditionalQuota | null>();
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
      .then((raw) => {
        if (scope.isActive()) setView({ api, path, items: readConditionalQuotas(raw) });
      })
      .catch((cause: unknown) => {
        if (scope.isActive()) {
          setError(cause instanceof ApiHttpError && cause.status === 403
            ? 'llmQuotaPolicyForbidden' : 'llmInvalidResponse');
        }
      });
    return () => scope.dispose();
  }, [api, path, revision]);

  const currentView = view?.api === api && view.path === path ? view : undefined;
  const canEdit = manage && currentView !== undefined;

  function reload() {
    setError(undefined);
    setRevision((value) => value + 1);
  }

  function open(row: ConditionalQuota | null) {
    setError(undefined);
    form.resetFields();
    form.setFieldsValue(row ? { ...initial, ...row, combined: !!row.limits,
      limits: { ...initial.limits, ...row.limits } } : initial);
    setEditing(row);
  }

  async function change(row: ConditionalQuota | null, values?: EditorFields) {
    const scope = scopeRef.current;
    if (!canEdit || !scope?.isActive() || submitting.current || (!row && !values)) return;
    let body: string | undefined;
    if (values) {
      try {
        // Omit the inactive controls even if the form retained an earlier edit.
        const { combined, limits, window, window_type, max_requests, ...common } = values;
        body = conditionalQuotaBody(combined
          ? { ...common, limits: limits && { ...limits,
            token_accounting: limits.tpm || limits.tpd ? limits.token_accounting : undefined,
            request_accounting: hasRequestLimit(limits) ? limits.request_accounting : undefined,
          } }
          : { ...common, window, window_type, max_requests }, row?.version);
      } catch {
        setError('llmQuotaPolicyInvalid');
        return;
      }
    }
    const item = row ? path + '/' + encodeURIComponent(row.id) : path;
    const url = row && !values ? item + '?version=' + encodeURIComponent(row.version) : item;
    submitting.current = true;
    setBusy(true);
    setError(undefined);
    try {
      await scope.request(url, { method: values ? (row ? 'PUT' : 'POST') : 'DELETE', body });
      if (scope.isActive()) reload();
    } catch (cause) {
      if (!scope.isActive()) return;
      if (cause instanceof ApiHttpError && [403, 404, 409].includes(cause.status)) {
        setEditing(undefined);
        setView(undefined);
        if (cause.status === 403) {
          refresh(t('llmQuotaPolicyForbidden'));
        } else {
          setError('llmConflict');
          setRevision((value) => value + 1);
        }
      } else {
        setError('llmWriteFailed');
      }
    } finally {
      if (scope.isActive()) {
        submitting.current = false;
        setBusy(false);
      }
    }
  }

  const notice = error && <Alert type="error" showIcon title={t(error)} />;
  const matchLabels = {
    caller_id: 'llmCallerId', member_id: 'llmBudgetMember', model_id: 'llmModel', provider_id: 'llmProvider',
  } as const;
  const groupLabel = (key: QuotaDimension) => Object.hasOwn(groupText, key)
    ? t(groupText[key as keyof typeof groupText]) : key;
  const tagKeys = [...new Set(providers.flatMap((provider) => Object.keys(provider.tags ?? {})))].sort();
  return (
    <Card
      title={t('llmQuotaPolicies')}
      extra={<Space>
        <Button onClick={reload} disabled={busy}>{t('refreshView')}</Button>
        {canEdit && <Button type="primary" onClick={() => open(null)}>{t('llmQuotaPolicyAdd')}</Button>}
      </Space>}
    >
      {editing === undefined && notice}
      {currentView && <Table
        size="small"
        rowKey="id"
        dataSource={currentView.items}
        pagination={{ pageSize: 10 }}
        scroll={{ x: true }}
        columns={[
          { title: t('name'), render: (_, row) => <Space orientation="vertical" size={0}>
            <strong>{row.name}</strong>{t(row.enabled ? 'llmOn' : 'llmOff')}
          </Space> },
          { title: t('llmQuotaPolicyMatch'), render: (_, row) => <Space orientation="vertical" size={0}>
            {Object.entries(row.match).filter(([key]) => Object.hasOwn(matchLabels, key)).map(([key, id]) => (
              <span key={key}>{t(matchLabels[key as keyof typeof matchLabels])} {id}</span>
            ))}
            {row.conditions?.length ? <span>{t('llmQuotaConditions')} ({countConditions(row.conditions)})</span>
              : !Object.keys(row.match).length && t('llmQuotaPolicyAll')}
          </Space> },
          { title: t('llmQuotaPolicyGroup'), render: (_, row) => row.group_by.map(groupLabel).join(' + ') },
          { title: t('llmQuotaLimits'), render: (_, row) => <Space orientation="vertical" size={0}>
            {row.limits ? quotaMetrics.map((key) => row.limits?.[key] !== undefined
              && <span key={key}>{t(metricText[key])} {row.limits[key]}</span>)
              : row.window && <span>{row.max_requests} / {t(windowText[row.window])}</span>}
            {t((row.limits?.window_type ?? row.window_type) === 'sliding' ? 'llmQuotaSliding' : 'llmQuotaFixed')}
            {hasRequestLimit(row.limits) && <span>{t('llmQuotaRequestAccounting')}{' '}
              {t(row.limits?.request_accounting === 'ccr_turn' ? 'llmQuotaPerTurn'
                : row.limits?.request_accounting === 'request' ? 'llmQuotaPerRequest' : 'llmQuotaPerAttempt')}</span>}
            {(row.limits?.tpm || row.limits?.tpd) && <span>{t('llmQuotaTokenAccounting')}{' '}
              {t(row.limits.token_accounting === 'completion' ? 'llmQuotaOnCompletion' : 'llmQuotaOnAdmission')}</span>}
          </Space> },
          { title: t('llmQuotaPolicySchedules'), render: (_, row) => row.schedules.length },
          { title: t('actions'), render: (_, row) => <Space>
            <Button onClick={() => open(row)} disabled={busy}>{t(canEdit ? 'llmEdit' : 'llmQuotaPolicyDetails')}</Button>
            {canEdit && <Popconfirm title={t('llmQuotaPolicyDeleteConfirm')} onConfirm={() => change(row)}>
              <Button danger disabled={busy}>{t('llmDelete')}</Button>
            </Popconfirm>}
          </Space> },
        ]}
      />}
      <Modal
        width={780}
        title={t(editing === null ? 'llmQuotaPolicyAdd' : 'llmQuotaPolicyDetails')}
        open={!!currentView && editing !== undefined}
        cancelText={t('cancel')}
        okText={t('llmSave')}
        okButtonProps={{ hidden: !canEdit }}
        confirmLoading={busy}
        onCancel={() => { if (!busy) { setEditing(undefined); setError(undefined); } }}
        onOk={() => form.submit()}
        forceRender
      >
        {editing !== undefined && notice}
        <Form
          form={form}
          layout="vertical"
          disabled={!canEdit || busy}
          onFinish={(values) => { if (editing !== undefined) void change(editing, values); }}
        >
          <Form.Item name="name" label={t('name')} rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item name="enabled" label={t('llmEnabled')} valuePropName="checked"><Switch /></Form.Item>
          <Form.Item name={['match', 'caller_id']} label={t('llmCallerId')}>
            <Input maxLength={64} />
          </Form.Item>
          {path.startsWith('/teams/') && <Form.Item name={['match', 'member_id']}
            label={t('llmBudgetMember')} extra={t('llmQuotaMemberHelp')}>
            <Input maxLength={36} />
          </Form.Item>}
          <Form.Item name={['match', 'model_id']} label={t('llmModel')}>
            <Select allowClear showSearch optionFilterProp="label" options={models.map((m) => ({ value: m.id, label: m.name }))} />
          </Form.Item>
          <Form.Item name={['match', 'provider_id']} label={t('llmProvider')}>
            <Select allowClear showSearch optionFilterProp="label" options={providers.map((p) => ({ value: p.id, label: p.name }))} />
          </Form.Item>
          <Form.Item name="conditions" label={t('llmQuotaConditions')} extra={t('llmQuotaConditionHelp')}>
            <ConditionEditor t={t} editable={canEdit && !busy} />
          </Form.Item>
          <Form.Item name="group_by" label={t('llmQuotaPolicyGroup')} extra={t('llmQuotaGroupHelp')}
            rules={[{ required: true, type: 'array', min: 1, max: maxQuotaDimensions }]}>
            <Select mode="tags" maxCount={maxQuotaDimensions} tokenSeparators={[',']} options={[
              ...quotaDimensions.map((value) => ({ value, label: groupLabel(value) })),
              ...tagKeys.map((key) => ({ value: 'tag:' + key, label: 'tag:' + key })),
            ]} />
          </Form.Item>
          <Form.Item name="combined" label={t('llmQuotaCombined')} valuePropName="checked">
            <Switch aria-label={t('llmQuotaCombined')} />
          </Form.Item>
          {combined ? <Space orientation="vertical">
            <Alert type="info" showIcon title={t('llmQuotaCombinedHelp')} />
            <Space wrap align="start">
              {quotaMetrics.map((key) => <Form.Item key={key} name={['limits', key]} label={t(metricText[key])}>
                <Input inputMode="numeric" maxLength={19} />
              </Form.Item>)}
              <Form.Item name={['limits', 'window_type']} label={t('llmQuotaWindowType')}>
                <Select options={[{ value: 'fixed', label: t('llmQuotaFixed') },
                  { value: 'sliding', label: t('llmQuotaSliding') }]} />
              </Form.Item>
            </Space>
            {hasRequestLimit(watchedLimits) && <Form.Item name={['limits', 'request_accounting']}
              label={t('llmQuotaRequestAccounting')}
              extra={t(watchedLimits?.request_accounting === 'ccr_turn' ? 'llmQuotaTurnHelp'
                : watchedLimits?.request_accounting === 'request' ? 'llmQuotaRequestHelp' : 'llmQuotaAttemptHelp')}>
              <Select options={[{ value: 'attempt', label: t('llmQuotaPerAttempt') },
                { value: 'request', label: t('llmQuotaPerRequest') },
                { value: 'ccr_turn', label: t('llmQuotaPerTurn') }]} />
            </Form.Item>}
            {(watchedLimits?.tpm || watchedLimits?.tpd) && <Form.Item name={['limits', 'token_accounting']}
              label={t('llmQuotaTokenAccounting')}
              extra={t(watchedLimits.token_accounting === 'completion' ? 'llmQuotaCompletionHelp' : 'llmQuotaAdmissionHelp')}>
              <Select options={[{ value: 'admission', label: t('llmQuotaOnAdmission') },
                { value: 'completion', label: t('llmQuotaOnCompletion') }]} />
            </Form.Item>}
          </Space> : <Space wrap align="start">
            <Form.Item name="max_requests" label={t('llmQuotaPolicyLimit')} rules={[{ required: true }]}>
              <Input inputMode="numeric" maxLength={19} />
            </Form.Item>
            <Form.Item name="window" label={t('llmQuotaPolicyWindow')}>
              <Select options={quotaWindows.map((value) => ({ value, label: t(windowText[value]) }))}
                onChange={(value) => { if (value === 'second') form.setFieldValue('window_type', 'fixed'); }} />
            </Form.Item>
            <Form.Item noStyle shouldUpdate={(a, b) => a.window !== b.window}>
              {({ getFieldValue }) => <Form.Item name="window_type" label={t('llmQuotaWindowType')}>
                <Select options={[{ value: 'fixed', label: t('llmQuotaFixed') },
                  { value: 'sliding', label: t('llmQuotaSliding'), disabled: getFieldValue('window') === 'second' }]} />
              </Form.Item>}
            </Form.Item>
          </Space>}
          <Form.List name="schedules">
            {(fields, { add, remove }) => (
              <Space orientation="vertical" style={{ width: '100%' }}>
                <strong>{t('llmQuotaPolicySchedules')}</strong>
                {fields.map(({ key, name }) => <Card key={key} size="small">
                  <Form.Item name={[name, 'timezone']} label={t('llmQuotaTimezone')}>
                    <Input placeholder="Asia/Shanghai" />
                  </Form.Item>
                  <Space wrap align="start">
                    <Form.Item name={[name, 'start_time']} label={t('llmQuotaStart')}>
                      <Input placeholder="09:00" maxLength={5} />
                    </Form.Item>
                    <Form.Item name={[name, 'end_time']} label={t('llmQuotaEnd')}>
                      <Input placeholder="18:00" maxLength={5} />
                    </Form.Item>
                  </Space>
                  <Form.Item name={[name, 'days_of_week']} label={t('llmQuotaWeekdays')}>
                    <Select mode="multiple" options={weekDays.map((value) => ({ value, label: t(weekdayText[value]) }))} />
                  </Form.Item>
                  <Form.Item name={[name, 'dates']} label={t('llmQuotaDates')} extra={t('llmQuotaScheduleMode')}>
                    <Select mode="tags" placeholder="YYYY-MM-DD" maxCount={32} open={false} />
                  </Form.Item>
                  {canEdit && <Button danger disabled={busy} onClick={() => remove(name)}>{t('llmDelete')}</Button>}
                </Card>)}
                {canEdit && fields.length < 8 && <Button disabled={busy} onClick={() => add({ timezone: 'UTC' })}>
                  {t('llmQuotaScheduleAdd')}
                </Button>}
              </Space>
            )}
          </Form.List>
        </Form>
      </Modal>
    </Card>
  );
}
