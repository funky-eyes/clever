import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import {
  conditionalQuotaBody, maxQuotaDimensions, quotaDimensions, quotaWindows, readConditionalQuotas, weekDays,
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
const initial: ConditionalQuotaFields = {
  name: '', enabled: true, match: {}, group_by: ['team'], window: 'minute', max_requests: '', schedules: [],
};

export function LlmConditionalQuotas({ api, t, path, manage, models, providers, refresh }: Props) {
  const [form] = Form.useForm<ConditionalQuotaFields>();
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
    form.setFieldsValue(row ?? initial);
    setEditing(row);
  }

  async function change(row: ConditionalQuota | null, values?: ConditionalQuotaFields) {
    const scope = scopeRef.current;
    if (!canEdit || !scope?.isActive() || submitting.current || (!row && !values)) return;
    let body: string | undefined;
    if (values) {
      try {
        body = conditionalQuotaBody(values, row?.version);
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
            {!Object.keys(row.match).length && t('llmQuotaPolicyAll')}
          </Space> },
          { title: t('llmQuotaPolicyGroup'), render: (_, row) => row.group_by.map(groupLabel).join(' + ') },
          { title: t('llmQuotaPolicyLimit'), render: (_, row) => row.max_requests + ' / ' + t(windowText[row.window]) },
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
          <Form.Item name="group_by" label={t('llmQuotaPolicyGroup')} extra={t('llmQuotaGroupHelp')}
            rules={[{ required: true, type: 'array', min: 1, max: maxQuotaDimensions }]}>
            <Select mode="tags" maxCount={maxQuotaDimensions} tokenSeparators={[',']} options={[
              ...quotaDimensions.map((value) => ({ value, label: groupLabel(value) })),
              ...tagKeys.map((key) => ({ value: 'tag:' + key, label: 'tag:' + key })),
            ]} />
          </Form.Item>
          <Space wrap align="start">
            <Form.Item name="max_requests" label={t('llmQuotaPolicyLimit')} rules={[{ required: true }]}>
              <Input inputMode="numeric" maxLength={19} />
            </Form.Item>
            <Form.Item name="window" label={t('llmQuotaPolicyWindow')}>
              <Select options={quotaWindows.map((value) => ({ value, label: t(windowText[value]) }))} />
            </Form.Item>
          </Space>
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
