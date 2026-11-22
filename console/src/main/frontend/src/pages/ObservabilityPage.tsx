import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Collapse, Col, Descriptions, Row, Space, Spin, Statistic, Switch, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { appendRuntimeSample, createDashboardScope, parseRuntimeSample, readHealth, readPrometheus, trendSegments, type DashboardScope, type Health, type RuntimePoint } from '../observability-data';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; t: (key: MessageKey) => string };
type Sample<T> = { value: T; at: number } | { error: string } | null;
const aborted = (e: unknown) => e instanceof DOMException && e.name === 'AbortError';
const text = (e: unknown) => e instanceof Error ? e.message : String(e);

function Trend({ points, label }: { points: { at: number; value: number | null }[]; label: string }) {
  const segments = trendSegments(points);
  if (!segments.length) return null;
  return <svg viewBox="0 0 200 50" width="100%" height="50" role="img" aria-label={label} preserveAspectRatio="none">
    {segments.map((points, index) => <polyline key={index} points={points} fill="none" stroke="currentColor" strokeWidth="2" vectorEffect="non-scaling-stroke" />)}
  </svg>;
}

export function ObservabilityPage({ api, t }: Props) {
  const [health, setHealth] = useState<Sample<Health>>(null);
  const [metrics, setMetrics] = useState<Sample<string>>(null);
  const [history, setHistory] = useState<RuntimePoint[]>([]);
  const [autoRefresh, setAutoRefresh] = useState(false);
  const [busy, setBusy] = useState(false);
  const tRef = useRef(t); tRef.current = t;
  const inFlight = useRef<DashboardScope | null>(null);
  const scopeRef = useRef<DashboardScope | null>(null);
  const refresh = useCallback(async (scope: DashboardScope) => {
    if (!scope.isActive() || inFlight.current === scope) return;
    inFlight.current = scope;
    setBusy(true); setHealth(null); setMetrics(null);
    const getHealth = async () => {
      try {
        const value = readHealth(await scope.request('/health')); scope.ensureActive();
        setHealth({ value, at: Date.now() });
      } catch (e) { if (scope.isActive() && !aborted(e)) setHealth({ error: e instanceof DOMException && e.name === 'TimeoutError' ? tRef.current('observabilityTimeout') : text(e) }); }
    };
    const getMetrics = async () => {
      try {
        const value = readPrometheus(await scope.request('/metrics')); scope.ensureActive();
        const at = Date.now();
        setMetrics({ value, at });
        setHistory(previous => appendRuntimeSample(previous, parseRuntimeSample(value, at)));
      } catch (e) { if (scope.isActive() && !aborted(e)) { setMetrics({ error: e instanceof DOMException && e.name === 'TimeoutError' ? tRef.current('observabilityTimeout') : text(e) }); setHistory([]); } }
    };
    await Promise.all([getHealth(), getMetrics()]);
    if (inFlight.current === scope) inFlight.current = null;
    if (scope.isActive()) setBusy(false);
  }, []);
  useLayoutEffect(() => {
    const scope = createDashboardScope(api); scopeRef.current = scope;
    setHistory([]); setHealth(null); setMetrics(null);
    void refresh(scope);
    return () => { scope.dispose(); if (scopeRef.current === scope) scopeRef.current = null; };
  }, [api, refresh]);
  useEffect(() => {
    if (!autoRefresh) return;
    const timer = window.setInterval(() => { const scope = scopeRef.current; if (scope && document.visibilityState === 'visible') void refresh(scope); }, 5000);
    return () => window.clearInterval(timer);
  }, [autoRefresh, refresh]);
  const latest = history.at(-1);
  const display = (value: number | null | undefined, suffix = '') => value == null ? t('observabilityNoSample') : `${Number(value.toFixed(2)).toLocaleString()}${suffix}`;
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
    <Card title={t('observabilityMetrics')} extra={<Space><Typography.Text>{t('observabilityAutoRefresh')}</Typography.Text><Switch aria-label={t('observabilityAutoRefresh')} checked={autoRefresh} onChange={setAutoRefresh} /></Space>}>
      <Typography.Paragraph type="secondary">{t('observabilityMetricsHint')}</Typography.Paragraph>
      <Typography.Paragraph type="secondary">{t('observabilityDashboardHint')}</Typography.Paragraph>
      {!metrics && <Spin />}
      {metrics && 'error' in metrics && <Alert type="error" showIcon message={t('observabilityUnavailable')} description={metrics.error} />}
      {metrics && 'value' in metrics && <>
        <Typography.Paragraph type="secondary">{t('observabilitySampledAt')}: {new Date(metrics.at).toLocaleString()}</Typography.Paragraph>
        {metrics.value ? <>
          <Row gutter={[16, 16]}>
            <Col xs={24} sm={12} lg={6}><Card size="small"><Statistic title={t('observabilityHeap')} value={display(latest?.heapUsed == null ? null : latest.heapUsed / 1048576, ' MiB')} /><Trend label={t('observabilityHeap')} points={history.map(p => ({ at: p.at, value: p.heapUsed }))} /></Card></Col>
            <Col xs={24} sm={12} lg={6}><Card size="small"><Statistic title={t('observabilityJdbcActive')} value={display(latest?.jdbcActive)} /><Typography.Text type="secondary">{t('observabilityJdbcPending')}: {display(latest?.jdbcPending)}</Typography.Text><Trend label={t('observabilityJdbcActive')} points={history.map(p => ({ at: p.at, value: p.jdbcActive }))} /></Card></Col>
            <Col xs={24} sm={12} lg={6}><Card size="small"><Statistic title={t('observabilityMcpRate')} value={display(latest?.mcpRate)} /><Trend label={t('observabilityMcpRate')} points={history.map(p => ({ at: p.at, value: p.mcpRate }))} /></Card></Col>
            <Col xs={24} sm={12} lg={6}><Card size="small"><Statistic title={t('observabilityMcpErrors')} value={display(latest?.mcpErrorRate, '%')} /><Trend label={t('observabilityMcpErrors')} points={history.map(p => ({ at: p.at, value: p.mcpErrorRate }))} /></Card></Col>
          </Row>
          <Typography.Paragraph type="secondary" style={{ marginTop: 16 }}>{t('observabilityTrend')}: {history.length} / 30. {t('observabilitySeriesNote')}</Typography.Paragraph>
          <Collapse items={[{ key: 'raw', label: t('observabilityRaw'), children: <pre style={{ maxHeight:500, overflow:'auto', whiteSpace:'pre-wrap', overflowWrap:'anywhere' }}>{metrics.value}</pre> }]} />
        </> : <Typography.Paragraph>{t('observabilityEmpty')}</Typography.Paragraph>}
      </>}
    </Card>
  </Space>;
}
