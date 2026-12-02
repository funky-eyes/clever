import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Form, Input, Select, Space, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { ApiHttpError } from '../api-error';
import { LlmConditionalQuotas } from './LlmConditionalQuotas';
import {
  estimatedTokenFields,
  llmPath,
  policyBody,
  quotaFields,
  readPolicy,
  readUsage,
  usageGroups,
  type LlmApi,
  type Limits,
  type Model,
  type Provider,
  type NumericReport,
  type Policy,
} from '../llm-data';

type Props = { api: LlmApi; t: (key: MessageKey) => string; team: string | null; models: Model[]; providers: Provider[] };
const quotaLabels = {
  rpm: 'llmRpm',
  concurrency: 'llmConcurrency',
  tpm: 'llmTpm',
  daily_tokens: 'llmDaily',
} as const;
const usageLabels = {
  audio_duration_ms: 'llmAudioDurationMillis',
  requests: 'llmRequests',
  attempts: 'llmAttempts',
  first_content_events: 'llmFirst',
  pending: 'llmPending',
  provider_reported: 'llmReported',
  estimated: 'llmEstimatedCompletions',
  unavailable: 'llmUnavailable',
  incomplete: 'llmIncomplete',
  success: 'llmSuccess',
  client_closed: 'llmClosed',
  timeout: 'llmTimeout',
  upstream_error: 'llmUpstreamError',
  shutdown: 'llmShutdown',
  input: 'llmInput',
  output: 'llmOutput',
  cached: 'llmCached',
  cache_creation: 'llmCacheCreation',
  total: 'llmTotal',
} as const;
const modelOptions = (models: Model[]) => models.map((m) => ({ label: m.name, value: m.id }));

export function LlmQuotaPanel(
  { api, t, team, models, providers, manage, refresh }: Props & { manage: boolean; refresh: (reason?: string) => void },
) {
  const [scope, setScope] = useState<'models' | 'callers' | 'targets'>('models');
  const [id, setId] = useState('');
  const [caller, setCaller] = useState('');
  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Space wrap>
        <Select
          aria-label={t('llmQuotaScope')}
          value={scope}
          onChange={(v) => {
            setScope(v);
            setId('');
            setCaller('');
          }}
          options={[
            { value: 'models', label: t('llmModel') },
            { value: 'targets', label: t('llmProvider') },
            { value: 'callers', label: t('llmCallerId') },
          ]}
        />
        {scope !== 'callers' ? (
          <Select
            style={{ minWidth: 240 }}
            aria-label={t(scope === 'models' ? 'llmModel' : 'llmProvider')}
            placeholder={t(scope === 'models' ? 'llmModel' : 'llmProvider')}
            showSearch
            optionFilterProp="label"
            value={id || undefined}
            onChange={setId}
            options={scope === 'models' ? modelOptions(models) : providers.map((p) => ({ label: p.name, value: p.id }))}
          />
        ) : (
          <Input.Search
            aria-label={t('llmCallerId')}
            placeholder={t('llmCallerId')}
            value={caller}
            onChange={(e) => {
              setCaller(e.target.value);
              setId('');
            }}
            enterButton={t('llmLoad')}
            onSearch={(v) => setId(v.trim())}
          />
        )}
      </Space>
      {id && (
        <QuotaEditor
          key={scope + id}
          api={api}
          t={t}
          manage={manage}
          path={(team === null ? '/llm/' : llmPath(team)) + 'quotas/' + scope + '/' + encodeURIComponent(id)}
        />
      )}
      <LlmConditionalQuotas
        api={api}
        t={t}
        manage={manage}
        models={models}
        providers={providers}
        refresh={refresh}
        path={(team === null ? '/llm/' : llmPath(team)) + 'quota-policies'}
      />
    </Space>
  );
}

function QuotaEditor({ api, t, manage, path }: { api: LlmApi; t: Props['t']; manage: boolean; path: string }) {
  const [form] = Form.useForm<Limits>();
  const [policy, setPolicy] = useState<Policy>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [revision, setRevision] = useState(0);
  const lifecycle = useRef<AbortController | null>(null);
  useEffect(() => {
    const c = new AbortController();
    lifecycle.current = c;
    setPolicy(undefined);
    form.resetFields();
    void api(path, { signal: c.signal, cache: 'no-store' })
      .then((raw) => {
        if (!c.signal.aborted) {
          const p = readPolicy(raw);
          setPolicy(p);
          form.setFieldsValue(Object.fromEntries(quotaFields.map((k) => [k, p[k] ?? ''])));
        }
      })
      .catch((e) => {
        if (!c.signal.aborted) setError(e instanceof ApiHttpError ? e.message : t('llmInvalidResponse'));
      });
    return () => c.abort();
  }, [api, path, revision, form, t]);
  async function save(v: Limits) {
    const c = lifecycle.current;
    if (!policy || !manage || busy || !c || c.signal.aborted) return;
    let body: string;
    try {
      body = policyBody(policy.version, v);
    } catch {
      setError(t('llmPositive'));
      return;
    }
    setBusy(true);
    setError('');
    try {
      await api(path, { method: 'PUT', body, signal: c.signal });
      if (!c.signal.aborted) {
        setPolicy(undefined);
        setRevision((i) => i + 1);
      }
    } catch (e) {
      if (!c.signal.aborted) {
        setError(
          e instanceof ApiHttpError && e.status === 409
            ? t('llmConflict')
            : e instanceof ApiHttpError
              ? e.message
              : t('llmWriteFailed'),
        );
        if (e instanceof ApiHttpError && [403, 404, 409].includes(e.status)) {
          setPolicy(undefined);
          if (e.status === 409) setRevision((i) => i + 1);
        }
      }
    } finally {
      if (!c.signal.aborted) setBusy(false);
    }
  }
  return (
    <Form form={form} layout="vertical" onFinish={save} style={{ maxWidth: 440 }}>
      {error && <Alert type="error" title={error} />}
      {policy && (
        <>
          <Typography.Paragraph>{t('llmLimitHint')}</Typography.Paragraph>
          {quotaFields.map((k) => (
            <Form.Item key={k} name={k} label={t(quotaLabels[k])}>
              <Input disabled={!manage} inputMode="numeric" maxLength={19} placeholder={t('llmUnlimited')} />
            </Form.Item>
          ))}
          {manage && (
            <Button type="primary" htmlType="submit" loading={busy}>
              {t('llmSave')}
            </Button>
          )}
        </>
      )}
    </Form>
  );
}
export function LlmUsagePanel({ api, t, team, models, providers }: Props) {
  const [model, setModel] = useState<string>();
  const [caller, setCaller] = useState('');
  const [provider, setProvider] = useState<string>();
  const [query, setQuery] = useState({ model: '', caller: '', provider: '', revision: 0 });
  const [report, setReport] = useState<NumericReport>();
  const [error, setError] = useState('');
  useEffect(() => {
    const c = new AbortController();
    setReport(undefined);
    setError('');
    const q = new URLSearchParams();
    if (query.model) q.set('model_id', query.model);
    if (query.provider) q.set('provider_id', query.provider);
    if (query.caller) q.set('caller_id', query.caller);
    void api((team === null ? '/llm/' : llmPath(team)) + 'usage' + (q.size ? '?' + q : ''), { signal: c.signal, cache: 'no-store' })
      .then((raw) => {
        if (!c.signal.aborted) setReport(readUsage(raw));
      })
      .catch((e) => {
        if (!c.signal.aborted) setError(e instanceof ApiHttpError ? e.message : t('llmInvalidResponse'));
      });
    return () => c.abort();
  }, [api, team, query, t]);
  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Space wrap>
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          aria-label={t('llmModel')}
          placeholder={t('llmAllModels')}
          value={model}
          onChange={setModel}
          style={{ minWidth: 200 }}
          options={modelOptions(models)}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          aria-label={t('llmProvider')}
          placeholder={t('llmProvider')}
          value={provider}
          onChange={setProvider}
          options={providers.map((p) => ({ label: p.name, value: p.id }))}
          style={{ minWidth: 180 }}
        />
        <Input
          aria-label={t('llmCallerId')}
          placeholder={t('llmCallerId')}
          value={caller}
          onChange={(e) => setCaller(e.target.value)}
        />
        <Button
          onClick={() =>
            setQuery((q) => ({
              model: model ?? '',
              caller: caller.trim(),
              provider: provider ?? '',
              revision: q.revision + 1,
            }))
          }
        >
          {t('llmQuery')}
        </Button>
      </Space>
      {error && <Alert type="error" title={error} />}
      {report &&
        Object.entries(usageGroups).map(([group, keys]) => (
          <Descriptions
            bordered
            key={group}
            size="small"
            column={{ xs: 1, sm: 2, lg: 3 }}
            items={keys.filter((k) => Object.hasOwn(report, k)).map((k) => ({
              key: k, label: t(usageLabels[k]), children: report[k] ?? t('llmUnknown'),
            }))}
          />
        ))}
      {report?.estimated_attempts && report.estimated_attempts !== '0' && (
        <Descriptions
          title={t('llmEstimatedTokens')}
          bordered
          size="small"
          column={{ xs: 1, sm: 2, lg: 3 }}
          items={estimatedTokenFields.map((key) => ({
            key, label: t(usageLabels[key]), children: report['estimated_' + key] ?? t('llmUnknown'),
          }))}
        />
      )}
    </Space>
  );
}
