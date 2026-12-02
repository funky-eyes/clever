import { useEffect, useState } from 'react';
import { Alert, Descriptions, Input, Space, Timeline, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { llmPath, type LlmApi } from '../llm-data';

type Props = { api: LlmApi; teamId: string | null; t: (key: MessageKey) => string };
type Lookup = { id: string; api: LlmApi; teamId: string | null };
type JsonObject = Record<string, unknown>;
type Result = { lookup: Lookup; detail?: JsonObject | null; error?: true };

const reasons: Readonly<Record<string, MessageKey>> = {
  completed: 'llmSuccess', success: 'llmSuccess', stream_opened: 'llmExplainStreamOpened',
  stream_guardrail_pending: 'llmExplainGuardrailPending',
  guardrail_blocked: 'llmExplainGuardrailBlocked', guardrail_unavailable: 'llmExplainGuardrailUnavailable',
  pending: 'llmPending', client_closed: 'llmClosed', shutdown: 'llmShutdown',
  timeout: 'llmTimeout', upstream_timeout: 'llmTimeout', upstream_error: 'llmUpstreamError',
  upstream_rate_limited: 'llmExplainRateLimited', upstream_overloaded: 'llmExplainOverloaded',
  upstream_quota_exhausted: 'llmExplainUpstreamQuota',
  upstream_connect_failed: 'llmExplainConnectFailed', protocol_incompatible: 'llmExplainProtocol',
  session_target_mismatch: 'llmExplainBinding', target_cooldown: 'llmExplainTargetCooldown',
  target_recovery_in_progress: 'llmExplainTargetRecovery', target_health_unavailable: 'llmExplainTargetHealth',
  target_background_unhealthy: 'llmExplainTargetUnhealthy',
  provider_account_unavailable: 'llmExplainAccountUnavailable',
  target_quota_exceeded: 'llmExplainQuota', quota_exceeded: 'llmExplainRequestQuota',
  cache_hit: 'llmExplainCache', semantic_cache_hit: 'llmExplainCache',
  budget_exceeded: 'llmExplainBudget', model_access_denied: 'llmExplainDenied',
  invalid_request: 'llmExplainInvalidRequest', target_price_unavailable: 'llmExplainPrice',
  routing_price_unavailable: 'llmExplainPrice', routing_price_changed: 'llmExplainPrice',
  fallback_limit: 'llmExplainFallbackLimit', fallback_not_required: 'llmExplainFallbackUnused',
  retry_unsafe: 'llmExplainRetryUnsafe', retry_not_permitted: 'llmExplainRetryUnsafe',
  retry_window_exhausted: 'llmTimeout', not_evaluated: 'llmExplainUnevaluated',
  semantic_other_target: 'llmExplainSemanticOther', request_quota_exceeded: 'llmExplainRequestQuota',
  upstream_unavailable: 'llmExplainUnavailable', service_unavailable: 'llmExplainUnavailable',
  responses_state_unavailable: 'llmExplainUnavailable',
  historical_attempts_only: 'llmExplainHistorical',
};
const strategies: Readonly<Record<string, MessageKey>> = {
  failover: 'llmRouteFailover', round_robin: 'llmRouteRoundRobin',
  consistent_hash: 'llmRouteConsistentHash', least_cost: 'llmRouteLeastCost',
  least_latency: 'llmRouteLeastLatency', least_busy: 'llmRouteLeastBusy', semantic: 'llmChatRoutingSemantic',
  ensemble: 'llmChatRoutingEnsemble', stateful_binding: 'llmRouteConsistentHash',
};
const requestId = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const object = (value: unknown): value is JsonObject =>
  value !== null && typeof value === 'object' && !Array.isArray(value);
const objects = (value: unknown): JsonObject[] => Array.isArray(value) ? value.filter(object) : [];
const string = (value: unknown) => typeof value === 'string' ? value : '';
const number = (value: unknown) => typeof value === 'number' && Number.isFinite(value) ? value : null;

export function LlmRequestExplanation({ api, teamId, t }: Props) {
  const [lookup, setLookup] = useState<Lookup>();
  const [result, setResult] = useState<Result>();
  const [invalid, setInvalid] = useState(false);
  const active = lookup?.api === api && lookup.teamId === teamId ? lookup : undefined;
  const current = result?.lookup === active ? result : undefined;

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const path = (teamId === null ? '/llm/' : llmPath(teamId)) + 'usage/explain';
    void api(path + '?' + new URLSearchParams({ request_id: active.id }), {
      cache: 'no-store', signal: controller.signal,
    }).then((body) => {
      if (!object(body) || body.request_id !== active.id ||
          (body.explanation !== null && !object(body.explanation))) throw new Error('Invalid explanation response');
      if (!controller.signal.aborted) setResult({ lookup: active, detail: body.explanation });
    }).catch(() => {
      if (!controller.signal.aborted) setResult({ lookup: active, error: true });
    });
    return () => controller.abort();
  }, [active, api, teamId]);

  const detail = current?.detail;
  const status = number(detail?.status);
  const reason = string(detail?.reason);
  const streamOutcome = string(detail?.attempt_outcome);
  const outcome = reason === 'stream_opened' && streamOutcome && streamOutcome !== 'pending' ? streamOutcome : reason;
  const alias = string(detail?.alias);
  const selected = string(detail?.selected_provider_id);
  const strategy = string(detail?.strategy);
  const skips = objects(detail?.skips);
  const attempts = objects(detail?.attempts);
  const label = (code: unknown) => t(Object.hasOwn(reasons, string(code)) ? reasons[string(code)] : 'llmExplainOther');

  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Typography.Text type="secondary">{t('llmExplainHint')}</Typography.Text>
      <Input.Search
        aria-label={t('llmExplainRequestId')}
        placeholder={t('llmExplainRequestId')}
        enterButton={t('llmExplainFind')}
        loading={!!active && !current}
        status={invalid ? 'error' : undefined}
        onChange={() => setInvalid(false)}
        onSearch={(value) => {
          const id = value.trim();
          if (!requestId.test(id)) {
            setInvalid(true);
            return;
          }
          setInvalid(false);
          setLookup({ id, api, teamId });
        }}
      />
      {invalid && <Alert showIcon type="warning" title={t('llmExplainInvalid')} />}
      {current?.error && <Alert showIcon type="error" title={t('llmExplainFailed')} />}
      {current?.detail === null && <Alert showIcon type="info" title={t('llmExplainEmpty')} />}
      {detail && <>
        <Descriptions bordered size="small" column={{ xs: 1, sm: 2 }} items={[
          { key: 'outcome', label: t('llmExplainOutcome'), children: label(outcome) },
          ...(status === null ? [] : [{ key: 'status', label: t('llmExplainHttpStatus'), children: status }]),
          ...(alias ? [{ key: 'alias', label: t('llmModel'), children: alias }] : []),
          ...(Object.hasOwn(strategies, strategy) ?
            [{ key: 'strategy', label: t('llmExplainStrategy'), children: t(strategies[strategy]) }] : []),
          ...(selected ? [{ key: 'selected', label: t('llmExplainSelected'), children: selected }] : []),
        ]} />
        {skips.length > 0 && <>
          <Typography.Text strong>{t('llmExplainSkipped')}</Typography.Text>
          <Timeline items={skips.map((skip) => ({
            children: <Space wrap>
              {label(skip.reason)}
              {string(skip.provider_id) && <Typography.Text code>{string(skip.provider_id)}</Typography.Text>}
            </Space>,
          }))} />
        </>}
        {attempts.length > 0 && <>
          <Typography.Text strong>{t('llmAttempts')}</Typography.Text>
          <Timeline items={attempts.map((attempt, index) => {
            const started = number(attempt.started_ms);
            const duration = number(attempt.duration_ns);
            return { children: <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
              { key: 'outcome', label: `${t('llmExplainAttempt')} ${number(attempt.attempt) ?? index + 1}`,
                children: label(attempt.reason ?? attempt.outcome) },
              { key: 'target', label: t('llmProvider'), children: string(attempt.provider_id) },
              { key: 'model', label: t('llmUpstreamModel'), children: string(attempt.provider_model) },
              ...(started === null ? [] : [{ key: 'started', label: t('llmExplainStarted'),
                children: new Date(started).toLocaleString() }]),
              ...(duration === null ? [] : [{ key: 'duration', label: t('llmExplainDuration'),
                children: `${Math.round(duration / 1e6)} ms` }]),
            ]} /> };
          })} />
        </>}
      </>}
    </Space>
  );
}
