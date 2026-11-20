import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Descriptions, Space, Spin, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { readHealth, readPrometheus, type Health } from '../observability-data';
import { createRequestScope, type RequestScope } from '../request-scope';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; t: (key: MessageKey) => string };
type Sample<T> = { value: T; at: number } | { error: string } | null;
const aborted = (e: unknown) => e instanceof DOMException && e.name === 'AbortError';
const text = (e: unknown) => e instanceof Error ? e.message : String(e);

export function ObservabilityPage({ api, t }: Props) {
  const [health, setHealth] = useState<Sample<Health>>(null);
  const [metrics, setMetrics] = useState<Sample<string>>(null);
  const [busy, setBusy] = useState(false);
  const scopeRef = useRef<RequestScope | null>(null);
  const refresh = useCallback(async (scope: RequestScope) => {
    if (!scope.isActive()) return;
    setBusy(true); setHealth(null); setMetrics(null);
    const getHealth = async () => {
      try {
        const value = readHealth(await scope.request('/health')); scope.ensureActive();
        setHealth({ value, at: Date.now() });
      } catch (e) { if (scope.isActive() && !aborted(e)) setHealth({ error: text(e) }); }
    };
    const getMetrics = async () => {
      try {
        const value = readPrometheus(await scope.request('/metrics')); scope.ensureActive();
        setMetrics({ value, at: Date.now() });
      } catch (e) { if (scope.isActive() && !aborted(e)) setMetrics({ error: text(e) }); }
    };
    await Promise.all([getHealth(), getMetrics()]);
    if (scope.isActive()) setBusy(false);
  }, []);
  useLayoutEffect(() => {
    const scope = createRequestScope(api); scopeRef.current = scope;
    void refresh(scope);
    return () => { scope.dispose(); if (scopeRef.current === scope) scopeRef.current = null; };
  }, [api, refresh]);
  return <Space orientation="vertical" size="large" style={{ width:'100%' }}>
    <Card title={t('observabilityTitle')} extra={<Button loading={busy} onClick={() => {
      const scope = scopeRef.current; if (scope) void refresh(scope);
    }}>{t('refreshView')}</Button>}>
      <Typography.Paragraph type="secondary">{t('observabilityDescription')}</Typography.Paragraph>
      <Typography.Paragraph type="secondary">{t('observabilityHealthHint')}</Typography.Paragraph>
      {!health && <Spin />}
      {health && 'error' in health && <Alert type="error" showIcon message={t('observabilityUnavailable')} description={health.error} />}
      {health && 'value' in health && <Descriptions column={1} items={[
        { key:'status', label:t('observabilityHealth'), children:health.value.status },
        { key:'name', label:t('name'), children:health.value.name },
        { key:'protocol', label:t('observabilityProtocol'), children:health.value.protocol },
        { key:'time', label:t('observabilitySampledAt'), children:new Date(health.at).toLocaleString() },
      ]} />}
      <Descriptions column={1} items={[
        { key:'version', label:t('observabilityVersion'), children:t('observabilityVersionUnavailable') },
        { key:'logs', label:t('observabilityLogsUnavailable'), children:t('observabilityUnavailable') },
      ]} />
    </Card>
    <Card title={t('observabilityMetrics')}>
      <Typography.Paragraph type="secondary">{t('observabilityMetricsHint')}</Typography.Paragraph>
      {!metrics && <Spin />}
      {metrics && 'error' in metrics && <Alert type="error" showIcon message={t('observabilityUnavailable')} description={metrics.error} />}
      {metrics && 'value' in metrics && <>
        <Typography.Paragraph type="secondary">{t('observabilitySampledAt')}: {new Date(metrics.at).toLocaleString()}</Typography.Paragraph>
        {metrics.value ? <pre style={{ maxHeight:500, overflow:'auto', whiteSpace:'pre-wrap', overflowWrap:'anywhere' }}>{metrics.value}</pre>
          : <Typography.Paragraph>{t('observabilityEmpty')}</Typography.Paragraph>}
      </>}
    </Card>
  </Space>;
}
