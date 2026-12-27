import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Form, Input, InputNumber, Modal, Select, Space, Switch, Tag, Typography } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import { supportsModelCapability, type LlmApi, type Model, type Provider } from '../llm-data';
import {
  canProbe, cooldownFields, cooldownForSave, cooldownStatuses, fallbackOrderForSave, hashSourcesForSave,
  probeFields, probeForSave, probePrompts, routingControls, savedTargetRetries, validCooldown, validHashSources,
  validBackoff, validProbe, validProbeObservation, validTargetRetries,
  type BackgroundCheck, type Backoff, type CooldownRules, type FallbackOrder, type HashSource, type ProbeObservation,
} from '../llm-routing-options';
import { upstreamModelHelp } from '../llm-provider-help';

const strategies = ['failover', 'round_robin', 'consistent_hash', 'least_cost', 'least_latency', 'least_busy'] as const;
type Strategy = typeof strategies[number];
const responsesSurfaces = {
  auto: 'llmResponsesSurfaceAuto', native: 'llmResponsesSurfaceNative', bridge: 'llmResponsesSurfaceBridge',
} as const;
type ResponsesSurface = keyof typeof responsesSurfaces;
const instructionPolicies = {
  legacy: 'llmInstructionLegacy', preserve: 'llmInstructionPreserve', as_user: 'llmInstructionAsUser',
} as const;
type InstructionPolicy = keyof typeof instructionPolicies;
const validInstructionPolicy = (value: unknown): value is InstructionPolicy =>
  typeof value === 'string' && Object.hasOwn(instructionPolicies, value);
const validResponsesSurface = (value: unknown): value is ResponsesSurface =>
  typeof value === 'string' && Object.hasOwn(responsesSurfaces, value);
type Target = {
  provider_id: string;
  provider_model: string;
  weight?: number;
  priority?: number;
  retries?: number | null;
  tags?: string[];
  timeout_ms?: number;
  stream_timeout_ms?: number;
  responses_surface?: ResponsesSurface;
  mid_conversation_system?: InstructionPolicy;
};
type RetryPolicy = {
  backoff?: Backoff;
  max_fallbacks: number;
  same_target_retries: number;
  delay_ms: number;
  retryable_statuses: number[];
  max_retry_after_ms: number;
};
type HealthPolicy = CooldownRules & { failure_threshold: number; cooldown_ms: number; background_check?: BackgroundCheck };
const cooldownOptions = cooldownStatuses.map(status => ({ value: status, label: String(status) }));
const probeStatusOptions = Array.from({ length: 300 }, (_, i) => ({ label: String(i + 300), value: i + 300 }));
const DEFAULT_HEALTH: HealthPolicy = { failure_threshold: 3, cooldown_ms: 30000 };
const healthLabels = {
  healthy: 'llmHealthHealthy',
  cooldown: 'llmHealthCooldown',
  recovery_due: 'llmHealthRecoveryDue',
  recovering: 'llmHealthRecovering',
  unhealthy: 'llmHealthUnhealthy',
} as const;
type TargetHealth = ProbeObservation & { provider_id: string; status: keyof typeof healthLabels };
type RoutingFields = {
  strategy: Strategy;
  fallback_order?: FallbackOrder;
  primary_weight?: number;
  primary_priority?: number;
  hash_on?: HashSource[];
  primary_retries?: number | null;
  primary_tags?: string[];
  primary_timeout_ms?: number;
  primary_stream_timeout_ms?: number;
  primary_responses_surface?: ResponsesSurface;
  primary_mid_conversation_system?: InstructionPolicy;
  targets: Target[];
  retry_policy: RetryPolicy;
  health_enabled: boolean;
  custom_triggers: boolean;
  background_enabled?: boolean;
  health_policy: HealthPolicy;
};

function validHealth(policy: HealthPolicy | undefined, targets: TargetHealth[] | undefined) {
  if (policy === undefined) return targets === undefined;
  return !!policy && Number.isInteger(policy.failure_threshold)
    && policy.failure_threshold >= 1 && policy.failure_threshold <= 10
    && Number.isInteger(policy.cooldown_ms) && policy.cooldown_ms >= 250 && policy.cooldown_ms <= 300000
    && validCooldown(policy) && validProbe(policy.background_check)
    && Array.isArray(targets) && targets.length <= 3
    && targets.every(target => typeof target?.provider_id === 'string' && Object.hasOwn(healthLabels, target.status)
      && validProbeObservation(target));
}
const RETRY_STATUSES = [409, 425, 429, 500, 503, 529];
const DEFAULT_RETRY: RetryPolicy = {
  max_fallbacks: 2, same_target_retries: 0, delay_ms: 0, retryable_statuses: [429], max_retry_after_ms: 0,
};

function validRetry(policy: RetryPolicy | undefined) {
  if (policy === undefined) return true;
  if (!policy) return false;
  const { max_fallbacks, same_target_retries, delay_ms, retryable_statuses, max_retry_after_ms } = policy;
  const bounded = (value: number, max: number) => Number.isInteger(value) && value >= 0 && value <= max;
  return bounded(max_fallbacks, 2) && bounded(same_target_retries, 2)
    && bounded(delay_ms, 5000) && bounded(max_retry_after_ms, 5000) && validBackoff(policy.backoff)
    && Array.isArray(retryable_statuses) && retryable_statuses.every(status => RETRY_STATUSES.includes(status))
    && new Set(retryable_statuses).size === retryable_statuses.length;
}
const validWeight = (weight: unknown): weight is number =>
  typeof weight === 'number' && Number.isInteger(weight) && weight >= 1 && weight <= 100;
const minPriority = -2147483648;
const maxPriority = 2147483647;
const validPriority = (priority: unknown): priority is number =>
  typeof priority === 'number' && Number.isInteger(priority) && priority >= minPriority && priority <= maxPriority;
const maxTargetTimeoutMs = 6_000_000;
const validTimeout = (value: unknown): boolean =>
  value === undefined || typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= maxTargetTimeoutMs;
const validTags = (tags: unknown): tags is string[] =>
  Array.isArray(tags) && tags.length <= 32
  && tags.every(tag => typeof tag === 'string' && tag.trim().length > 0 && /^[ -~]{1,128}$/.test(tag) && !tag.includes(','));
type Props = {
  api: LlmApi;
  t: (key: MessageKey) => string;
  path: string;
  model: Model;
  providers: Provider[];
  manage: boolean;
  close: () => void;
  refresh: (reason?: string) => void;
};

export function LlmFallbacks({ api, t, path, model, providers, manage, close, refresh }: Props) {
  const [form] = Form.useForm<RoutingFields>();
  const strategy = Form.useWatch('strategy', form);
  const sources = Form.useWatch('hash_on', form);
  const sourceTypes = [
    { value: 'header', label: t('llmHashHeader') }, { value: 'cookie', label: t('llmHashCookie') },
    { value: 'api_key', label: t('llmHashKey') }, { value: 'client_ip', label: t('llmHashIp') },
  ];
  const healthEnabled = Form.useWatch('health_enabled', form);
  const customTriggers = Form.useWatch('custom_triggers', form);
  const backgroundEnabled = Form.useWatch('background_enabled', form);
  const probeInterval = Form.useWatch(['health_policy', 'background_check', 'interval_seconds'], form);
  const showProbes = canProbe(model, providers.find(provider => provider.id === model.provider_id)?.adapter);
  const targets = Form.useWatch('targets', form);
  const savedTargets = useRef<readonly Target[]>([]);
  const [targetHealth, setTargetHealth] = useState<TargetHealth[]>([]);
  const showResponsesSurface = model.capability === 'responses_auto';
  const instructionOptions = Object.entries(instructionPolicies).map(([value, label]) => ({ value, label: t(label) }));
  const showInstructionPolicy = ['chat', 'responses_bridge', 'responses_auto'].includes(model.capability);
  const surfaceOptions = (provider: Provider | undefined) => Object.entries(responsesSurfaces)
    .filter(([value]) => value !== 'native' || !provider || supportsModelCapability(provider.adapter, 'responses'))
    .map(([value, label]) => ({ value, label: t(label) }));
  const { showTimeouts, showRoutingOptions } = routingControls(model.capability);
  const showWeights = strategy === 'round_robin' || strategy === 'consistent_hash' || strategy === 'least_busy';
  const [version, setVersion] = useState<number>();
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const active = useRef<AbortController | null>(null);
  useEffect(() => {
    const c = new AbortController();
    active.current = c;
    setVersion(undefined);
    setTargetHealth([]);
    setError('');
    void api(path, { signal: c.signal, cache: 'no-store' })
      .then((raw) => {
        if (c.signal.aborted) return;
        const policy = raw as Partial<RoutingFields> & { version: number; target_health?: TargetHealth[] };
        if (
          !Number.isSafeInteger(policy?.version) ||
          policy.version < 0 ||
          !Array.isArray(policy.targets) ||
          policy.targets.length > 2 ||
          (policy.strategy !== undefined && !strategies.includes(policy.strategy)) ||
          (policy.fallback_order !== undefined && (policy.strategy !== 'round_robin' ||
            !['registered', 'cyclic'].includes(policy.fallback_order))) ||
          (policy.primary_weight !== undefined && !validWeight(policy.primary_weight)) ||
          (policy.primary_priority !== undefined && !validPriority(policy.primary_priority)) ||
          (policy.primary_tags !== undefined && !validTags(policy.primary_tags)) ||
          !validTimeout(policy.primary_timeout_ms) || !validTimeout(policy.primary_stream_timeout_ms) ||
          (policy.primary_responses_surface !== undefined && !validResponsesSurface(policy.primary_responses_surface)) ||
          (policy.primary_mid_conversation_system !== undefined && !validInstructionPolicy(policy.primary_mid_conversation_system)) ||
          !validHashSources(policy.hash_on) || !validTargetRetries(policy.primary_retries) ||
          !validRetry(policy.retry_policy) ||
          !validHealth(policy.health_policy, policy.target_health) ||
          !policy.targets.every((v) => typeof v?.provider_id === 'string' && typeof v.provider_model === 'string'
            && (v.weight === undefined || validWeight(v.weight))
            && (v.priority === undefined || validPriority(v.priority))
            && (v.tags === undefined || validTags(v.tags))
            && validTargetRetries(v.retries) && validTimeout(v.timeout_ms) && validTimeout(v.stream_timeout_ms)
            && (v.responses_surface === undefined || validResponsesSurface(v.responses_surface))
            && (v.mid_conversation_system === undefined || validInstructionPolicy(v.mid_conversation_system)))
        )
          throw Error(t('llmInvalidResponse'));
        if (policy.version !== model.version) throw Error(t('llmConflict'));
        savedTargets.current = policy.targets;
        setVersion(policy.version);
        setTargetHealth(policy.target_health ?? []);
        form.setFieldsValue({
          strategy: policy.strategy ?? 'failover',
          fallback_order: policy.fallback_order ?? 'registered',
          primary_weight: policy.primary_weight ?? 1,
          primary_priority: policy.primary_priority ?? 0,
          hash_on: policy.hash_on ?? [],
          primary_retries: policy.primary_retries,
          primary_tags: policy.primary_tags ?? [],
          primary_timeout_ms: policy.primary_timeout_ms ?? 0,
          primary_stream_timeout_ms: policy.primary_stream_timeout_ms ?? 0,
          primary_responses_surface: policy.primary_responses_surface ?? 'auto',
          primary_mid_conversation_system: policy.primary_mid_conversation_system ?? 'legacy',
          targets: policy.targets.map(target => ({
            ...target, weight: target.weight ?? 1, priority: target.priority ?? 0, tags: target.tags ?? [],
            timeout_ms: target.timeout_ms ?? 0, stream_timeout_ms: target.stream_timeout_ms ?? 0,
            responses_surface: target.responses_surface ?? 'auto',
            mid_conversation_system: target.mid_conversation_system ?? 'legacy',
          })),
          retry_policy: { backoff: 'fixed', ...(policy.retry_policy ?? DEFAULT_RETRY) },
          health_enabled: policy.health_policy !== undefined,
          custom_triggers: policy.health_policy?.trigger_statuses !== undefined,
          background_enabled: policy.health_policy?.background_check !== undefined,
          health_policy: {
            ...(policy.health_policy ?? DEFAULT_HEALTH),
            ...cooldownFields(policy.health_policy),
            background_check: probeFields(policy.health_policy?.background_check),
          },
        });
      })
      .catch((e) => {
        if (!c.signal.aborted) setError(e instanceof Error ? e.message : t('llmInvalidResponse'));
      });
    return () => c.abort();
  }, [api, path, model.version, form, t]);

  async function save(values: RoutingFields) {
    const c = active.current;
    if (!c || c.signal.aborted || saving || !manage || version === undefined) return;
    setSaving(true);
    try {
      const { health_enabled, health_policy, background_enabled, custom_triggers, ...routing } = values;
      if (showTimeouts) {
        routing.primary_retries = showRoutingOptions ? routing.primary_retries ?? null : undefined;
        routing.primary_timeout_ms ??= 0;
        routing.primary_stream_timeout_ms ??= 0;
        routing.targets = routing.targets?.map(target => ({
          ...target, retries: showRoutingOptions ? target.retries ?? null : undefined,
          timeout_ms: target.timeout_ms ?? 0, stream_timeout_ms: target.stream_timeout_ms ?? 0,
        })) ?? [];
      }
      const hashOn = routing.strategy === 'consistent_hash' ? hashSourcesForSave(routing.hash_on) : null;
      if (hashOn && !validHashSources(hashOn)) throw Error(t('llmInvalidHashSources'));
      await api(path, { method: 'PUT', signal: c.signal, body: JSON.stringify({
        ...routing, version, hash_on: showRoutingOptions ? hashOn : undefined,
        fallback_order: showRoutingOptions ? fallbackOrderForSave(routing.strategy, routing.fallback_order) : undefined,
        targets: routing.targets ?? [],
        health_policy: health_enabled ? {
          ...health_policy,
          ...(showRoutingOptions ? cooldownForSave(custom_triggers, health_policy) : {}),
          background_check: showProbes ? probeForSave(background_enabled, health_policy.background_check) : undefined,
        } : null,
      }) });
      if (!c.signal.aborted) {
        close();
        refresh();
      }
    } catch (e) {
      if (c.signal.aborted) return;
      if (e instanceof ApiHttpError && [403, 404, 409].includes(e.status)) {
        close();
        refresh(e.status === 409 ? t('llmConflict') : e.message);
      } else setError(e instanceof Error ? e.message : t('llmWriteFailed'));
    } finally {
      if (!c.signal.aborted) setSaving(false);
    }
  }
  return (
    <Modal
      open
      title={t('llmFallbacks')}
      onCancel={close}
      footer={manage ? undefined : null}
      onOk={() => form.submit()}
      confirmLoading={saving}
      okButtonProps={{ disabled: version === undefined }}
    >
      <Typography.Paragraph>
        {model.name}
      </Typography.Paragraph>
      {error && <Alert title={error} type="error" />}
      <Form form={form} layout="vertical" onFinish={save} disabled={!manage || version === undefined || saving}>
        <Form.Item name="strategy" label={t('llmRoutingStrategy')} rules={[{ required: true }]}>
          <Select options={[
            { value: 'failover', label: t('llmRouteFailover') },
            { value: 'round_robin', label: t('llmRouteRoundRobin') },
            { value: 'consistent_hash', label: t('llmRouteConsistentHash') },
            { value: 'least_cost', label: t('llmRouteLeastCost') },
            { value: 'least_latency', label: t('llmRouteLeastLatency') },
            { value: 'least_busy', label: t('llmRouteLeastBusy') },
          ]} />
        </Form.Item>
        {showRoutingOptions && strategy === 'round_robin' &&
          <Form.Item name="fallback_order" label={t('llmFallbackOrder')} extra={t('llmFallbackOrderHelp')}>
            <Select options={[
              { value: 'registered', label: t('llmRegisteredOrder') },
              { value: 'cyclic', label: t('llmCyclicOrder') },
            ]} />
          </Form.Item>}
        {showRoutingOptions && strategy === 'consistent_hash' && <>
          <Typography.Paragraph>{t('llmAffinityHeader')}</Typography.Paragraph>
          <Form.List name="hash_on">
            {(fields, { add, remove, move }) => <>
              {fields.map(({ key, name }) => <Space key={key} align="start" wrap>
                <Form.Item name={[name, 'type']} label={t('llmHashSource')} rules={[{ required: true }]}>
                  <Select options={sourceTypes} style={{ minWidth: 150 }} />
                </Form.Item>
                {['header', 'cookie'].includes(sources?.[name]?.type ?? '') &&
                  <Form.Item name={[name, 'name']} label={t('llmHashName')} rules={[{ required: true, whitespace: true }]}>
                    <Input maxLength={64} />
                  </Form.Item>}
                {manage && <Space>
                  {name > 0 && <Button onClick={() => move(name, name - 1)}>{t('llmEarlier')}</Button>}
                  <Button onClick={() => remove(name)}>{t('llmDelete')}</Button>
                </Space>}
              </Space>)}
              {manage && fields.length < 8 && <Form.Item>
                <Button onClick={() => add({ type: 'header' })}>{t('llmHashAdd')}</Button>
              </Form.Item>}
            </>}
          </Form.List>
        </>}
        {strategy === 'least_cost' && <Typography.Paragraph>{t('llmLeastCostHelp')}</Typography.Paragraph>}
        {strategy === 'least_latency' && <Typography.Paragraph>{t('llmLeastLatencyHelp')}</Typography.Paragraph>}
        {strategy === 'least_busy' && <Typography.Paragraph>{t('llmLeastBusyHelp')}</Typography.Paragraph>}
        {showWeights && (
          <Form.Item name="primary_weight" label={t('llmPrimaryWeight')} rules={[{ required: true }]}>
            <InputNumber min={1} max={100} precision={0} />
          </Form.Item>
        )}
        <Form.Item name="primary_priority" label={t('llmPrimaryPriority')} extra={t('llmPriorityHelp')}
          rules={[{ required: true }]}>
          <InputNumber min={minPriority} max={maxPriority} precision={0} />
        </Form.Item>
        <Form.Item name="primary_tags" label={t('llmPrimaryRoutingTags')} extra={t('llmRoutingTagsHelp')}>
          <Select mode="tags" maxCount={32} />
        </Form.Item>
        {showResponsesSurface && <Form.Item name="primary_responses_surface" label={t('llmPrimaryResponsesSurface')}
          extra={t('llmResponsesSurfaceHelp')} rules={[{ required: true }]}>
          <Select options={surfaceOptions(providers.find(provider => provider.id === model.provider_id))} />
        </Form.Item>}
        {showInstructionPolicy && <Form.Item name="primary_mid_conversation_system" label={t('llmPrimaryInstructionPolicy')}
          extra={t('llmInstructionPolicyHelp')}>
          <Select options={instructionOptions} />
        </Form.Item>}
        {showTimeouts && <>
          <Form.Item name="primary_timeout_ms" label={t('llmPrimaryAttemptTimeout')}
            extra={t('llmAttemptTimeoutHelp')}>
            <InputNumber min={0} max={maxTargetTimeoutMs} precision={0} />
          </Form.Item>
          <Form.Item name="primary_stream_timeout_ms" label={t('llmPrimaryStreamTimeout')}
            extra={t('llmStreamTimeoutHelp')}>
            <InputNumber min={0} max={maxTargetTimeoutMs} precision={0} />
          </Form.Item>
        </>}
        <Typography.Text strong>{t('llmRetryPolicy')}</Typography.Text>
        <Form.Item name={['retry_policy', 'max_fallbacks']} label={t('llmMaxFallbacks')} rules={[{ required: true }]}>
          <InputNumber min={0} max={2} precision={0} />
        </Form.Item>
        <Form.Item name={['retry_policy', 'same_target_retries']} label={t('llmSameTargetRetries')} rules={[{ required: true }]}>
          <InputNumber min={0} max={2} precision={0} />
        </Form.Item>
        {showRoutingOptions && <Form.Item name="primary_retries" label={t('llmPrimaryRetries')} extra={t('llmRetryInherit')}>
          <InputNumber min={0} max={5} precision={0} />
        </Form.Item>}
        {showRoutingOptions && <Form.Item name={['retry_policy', 'backoff']} label={t('llmRetryBackoff')}
          extra={t('llmRetryBackoffHint')} rules={[{ required: true }]}>
          <Select options={[
            { value: 'fixed', label: t('llmRetryFixed') },
            { value: 'exponential', label: t('llmRetryExponential') },
          ]} />
        </Form.Item>}
        <Form.Item name={['retry_policy', 'delay_ms']} label={t('llmRetryDelay')} rules={[{ required: true }]}>
          <InputNumber min={0} max={5000} precision={0} />
        </Form.Item>
        <Form.Item name={['retry_policy', 'retryable_statuses']} label={t('llmRetryStatuses')}>
          <Select mode="multiple" options={RETRY_STATUSES.map(status => ({ value: status, label: String(status) }))}/>
        </Form.Item>
        <Form.Item name={['retry_policy', 'max_retry_after_ms']} label={t('llmRetryAfterCap')}
          extra={t('llmRetryAfterHelp')} rules={[{ required: true }]}>
          <InputNumber min={0} max={5000} precision={0} />
        </Form.Item>
        <Form.Item name="health_enabled" label={t('llmHealthEnable')} valuePropName="checked"
          extra={t('llmHealthHelp')}>
          <Switch />
        </Form.Item>
        {healthEnabled && <>
          <Form.Item name={['health_policy', 'failure_threshold']} label={t('llmHealthThreshold')}
            rules={[{ required: true }]}>
            <InputNumber min={1} max={10} precision={0} />
          </Form.Item>
          <Form.Item name={['health_policy', 'cooldown_ms']} label={t('llmHealthCooldownMs')}
            rules={[{ required: true }]}>
            <InputNumber min={250} max={300000} precision={0} />
          </Form.Item>
          {showRoutingOptions && <>
            <Form.Item name="custom_triggers" label={t('llmHealthCustomStatuses')} valuePropName="checked"
              extra={t('llmHealthCustomHelp')}>
              <Switch />
            </Form.Item>
            {customTriggers && <Form.Item name={['health_policy', 'trigger_statuses']} label={t('llmHealthStatuses')}
              extra={t('llmHealthStatusesHelp')}>
              <Select mode="multiple" maxCount={16} options={cooldownOptions} />
            </Form.Item>}
            <Space wrap align="start">
              <Form.Item name={['health_policy', 'trigger_on_timeout']} label={t('llmHealthTimeout')} valuePropName="checked">
                <Switch />
              </Form.Item>
              <Form.Item name={['health_policy', 'trigger_on_transport']} label={t('llmHealthTransport')} valuePropName="checked">
                <Switch />
              </Form.Item>
            </Space>
            <Form.Item name={['health_policy', 'max_retry_after_ms']} label={t('llmHealthHintLimit')}
              extra={t('llmHealthHintHelp')} rules={[{ required: true }, {
                validator: (_, value) => validCooldown({ max_retry_after_ms: value })
                  ? Promise.resolve() : Promise.reject(new Error(t('llmHealthHintHelp'))),
              }]}>
              <InputNumber min={0} max={600000} precision={0} />
            </Form.Item>
          </>}
          {showProbes && <Form.Item name="background_enabled" label={t('llmProbeEnable')} valuePropName="checked"
            extra={t('llmProbeHelp')}>
            <Switch />
          </Form.Item>}
          {showProbes && backgroundEnabled && <>
            <Form.Item name={['health_policy', 'background_check', 'prompt']} label={t('llmProbePrompt')}
              rules={[{ required: true }]}>
              <Select options={probePrompts.map(value => ({ value, label: value }))} />
            </Form.Item>
            <Space wrap align="start">
              <Form.Item name={['health_policy', 'background_check', 'max_tokens']} label={t('llmProbeTokenLimit')}
                rules={[{ required: true }]}>
                <InputNumber min={1} max={32} precision={0} />
              </Form.Item>
              <Form.Item name={['health_policy', 'background_check', 'interval_seconds']} label={t('llmProbeInterval')}
                rules={[{ required: true }]}>
                <InputNumber min={5} max={3600} precision={0} />
              </Form.Item>
              <Form.Item name={['health_policy', 'background_check', 'timeout_seconds']} label={t('llmProbeTimeout')}
                dependencies={[['health_policy', 'background_check', 'interval_seconds']]}
                rules={[{ type: 'integer', required: true, min: 1, max: Math.min(10, probeInterval ?? 10) }]}>
                <InputNumber min={1} max={Math.min(10, probeInterval ?? 10)} precision={0} />
              </Form.Item>
            </Space>
            <Form.Item name={['health_policy', 'background_check', 'ignore_statuses']} label={t('llmProbeIgnore')}
              extra={t('llmProbeIgnoreHelp')}>
              <Select mode="multiple" maxCount={16} options={probeStatusOptions} />
            </Form.Item>
            <Form.Item name={['health_policy', 'background_check', 'stale_after_seconds']} label={t('llmProbeExpiry')}
              extra={t('llmProbeExpiryHelp')}>
              <InputNumber min={1} max={10800} precision={0} />
            </Form.Item>
          </>}
          {targetHealth.length > 0 && <Space wrap aria-label={t('llmTargetHealth')}>
            {targetHealth.map(({ provider_id, status, last_check_at_ms, last_check_status }) =>
              <Space key={provider_id} orientation="vertical" size="small">
                <Tag>{providers.find(provider => provider.id === provider_id)?.name ?? provider_id} · {t(healthLabels[status])}</Tag>
                {last_check_at_ms !== undefined && <Typography.Text type="secondary">
                  {t('llmProbeLast')} · {new Date(last_check_at_ms).toLocaleString()}
                  {last_check_status !== undefined && <> · {last_check_status}</>}
                </Typography.Text>}
              </Space>)}
          </Space>}
        </>}
        <Form.List name="targets">
          {(fields, { add, remove, move }) => (
            <>
              {fields.map(({ key, name }) => {
                const provider = providers.find((row) => row.id === targets?.[name]?.provider_id);
                const modelHelp = upstreamModelHelp(provider?.adapter, model.capability);
                return (
                  <div key={key}>
                    <Form.Item label={t('llmProvider')} name={[name, 'provider_id']} rules={[{ required: true }]}>
                      <Select
                        onChange={(providerId: string) => {
                          if (showRoutingOptions)
                            form.setFieldValue(['targets', name, 'retries'], savedTargetRetries(savedTargets.current, providerId));
                        }}
                        showSearch
                        optionFilterProp="label"
                        options={providers
                          .filter((p) => p.id !== model.provider_id && supportsModelCapability(p.adapter, model.capability))
                          .map((p) => ({ label: p.name, value: p.id }))}
                      />
                    </Form.Item>
                    <Form.Item label={t('llmUpstreamModel')} name={[name, 'provider_model']} rules={[{ required: true }]}
                      extra={modelHelp && t(modelHelp)}>
                      <Input maxLength={255} />
                    </Form.Item>
                    {showWeights && (
                      <Form.Item label={t('llmTargetWeight')} name={[name, 'weight']} rules={[{ required: true }]}>
                        <InputNumber min={1} max={100} precision={0} />
                      </Form.Item>
                    )}
                    <Form.Item label={t('llmTargetPriority')} name={[name, 'priority']} rules={[{ required: true }]}>
                      <InputNumber min={minPriority} max={maxPriority} precision={0} />
                    </Form.Item>
                    <Form.Item label={t('llmTargetRoutingTags')} name={[name, 'tags']}>
                      <Select mode="tags" maxCount={32} />
                    </Form.Item>
                    {showResponsesSurface && <Form.Item name={[name, 'responses_surface']}
                      label={t('llmFallbackResponsesSurface')}>
                      <Select options={surfaceOptions(provider)} />
                    </Form.Item>}
                    {showInstructionPolicy && <Form.Item name={[name, 'mid_conversation_system']}
                      label={t('llmTargetInstructionPolicy')}>
                      <Select options={instructionOptions} />
                    </Form.Item>}
                    {showRoutingOptions && <Form.Item label={t('llmTargetRetries')} name={[name, 'retries']} extra={t('llmRetryInherit')}>
                      <InputNumber min={0} max={5} precision={0} />
                    </Form.Item>}
                    {showTimeouts && <>
                      <Form.Item label={t('llmTargetAttemptTimeout')} name={[name, 'timeout_ms']}>
                        <InputNumber min={0} max={maxTargetTimeoutMs} precision={0} />
                      </Form.Item>
                      <Form.Item label={t('llmTargetStreamTimeout')} name={[name, 'stream_timeout_ms']}>
                        <InputNumber min={0} max={maxTargetTimeoutMs} precision={0} />
                      </Form.Item>
                    </>}
                    {manage && (
                      <Space>
                        {name > 0 && <Button onClick={() => move(name, name - 1)}>{t('llmEarlier')}</Button>}
                        <Button onClick={() => remove(name)}>{t('llmDelete')}</Button>
                      </Space>
                    )}
                  </div>
                );
              })}
              {manage && fields.length < 2 && <Button onClick={() => add({ weight: 1, priority: 0, tags: [], responses_surface: 'auto', mid_conversation_system: 'legacy' })}>{t('llmAddTarget')}</Button>}
            </>
          )}
        </Form.List>
      </Form>
    </Modal>
  );
}
