import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, InputNumber, Modal, Select, Skeleton, Space, Switch } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import {
  azureCategories, binding, canRewrite, changeInspector, isScreening, credentialModes, inspectionServices, inspectorFields, inspectorPayload, inputWindows,
  lakeraProject, moderationCategory, moderationModel, sameModerationTarget, storedLakeraBase, storedProject, storedService, validEntities, validInspector,
  type InspectionService, type InspectorFields, type InspectorView,
} from '../llm-external-guardrails';
import type { LlmApi, Model, Provider } from '../llm-data';
import { headroomFields, headroomPayload, validHeadroom, type Headroom } from '../llm-headroom';
import { detectors, guardrailMatchers, localRuleFields, localRulePayload, MAX_LITERAL_LENGTH, validLocalRule,
  type GuardrailRule, type GuardrailRuleField } from '../llm-local-guardrails';

const MAX_RULES = 32;
const MAX_TTL_SECONDS = 604800;
const modes = { monitor: 'llmGuardrailMonitor', enforce: 'llmGuardrailEnforce' } as const;
const directions = { input: 'llmGuardrailInput', output: 'llmGuardrailOutput', both: 'llmGuardrailBoth' } as const;
const categoryLabels = { Hate: 'llmScreenHate', SelfHarm: 'llmScreenSelfHarm', Violence: 'llmScreenViolence', Sexual: 'llmScreenSexual' } as const;
const actions = { block: 'llmGuardrailBlock', redact: 'llmGuardrailRedact' } as const;
const defaultRule: GuardrailRuleField = { direction: 'input', action: 'block', matcher: 'literal', pattern: '', case_sensitive: true };

const minThreshold = 0.95;
const maxRoutingExamples = 8;
const maxExampleLength = 512;
const maxPanelSize = 2;
const routingModes = {
  standard: 'llmChatRoutingStandard', semantic: 'llmChatRoutingSemantic', ensemble: 'llmChatRoutingEnsemble',
} as const;
const decisionBackends = {
  embeddings: 'llmRoutingBackendEmbeddings',
  gemini_decision: 'llmRoutingBackendGemini',
  jev: 'llmRoutingBackendJev',
} as const;
type ClassifierType = 'gemini_decision' | 'jev';
const routingFailures = { default: 'llmChatRoutingUseDefault', error: 'llmChatRoutingReturnError' } as const;
const validId = (value: unknown): value is string => typeof value === 'string' && /^[A-Za-z0-9_-]{1,36}$/.test(value);

type Semantic = { embedding_model_id: string; threshold: number; include_history?: boolean; include_user_role?: boolean };
type SemanticRouting = {
  default_provider_id: string;
  failure_mode: keyof typeof routingFailures;
  session_affinity?: { enabled: boolean; ttl_seconds: number };
  embedding_model_id?: string;
  threshold?: number;
  examples?: { text: string; provider_id: string; threshold?: number }[];
  classifier?: { type: ClassifierType; model_id: string; min_confidence: number; timeout_ms: number };
  routes?: { name: string; description: string; provider_id: string }[];
};
type Ensemble = {
  panel_provider_ids: string[];
  judge_provider_id: string;
  min_successful: number;
  stream_judge?: boolean;
  aggregate_usage?: boolean;
};
type Policy = {
  version: number;
  guardrails: { mode: keyof typeof modes; rules: GuardrailRule[]; input_messages?: keyof typeof inputWindows } | null;
  cache_ttl_seconds: number;
  cache_scope?: 'caller' | 'team';
  external_guardrails?: InspectorView | null;
  headroom?: (Headroom & { has_credential: boolean }) | null;
  semantic_cache?: Semantic | null;
  semantic_routing?: SemanticRouting | null;
  ensemble?: Ensemble | null;
};
type Fields = {
  guardrails_enabled: boolean;
  mode: keyof typeof modes;
  input_messages: keyof typeof inputWindows;
  rules?: GuardrailRuleField[];
  cache_ttl_seconds: number;
  externalEnabled: boolean;
  external: InspectorFields;
  inspectorCredentialMode: keyof typeof credentialModes;
  inspectorCredential?: string;
  headroomEnabled: boolean;
  headroom: Headroom;
  headroomCredentialMode: keyof typeof credentialModes;
  headroomCredential?: string;
  semanticEnabled: boolean;
  semantic: Semantic;
  routingMode: keyof typeof routingModes;
  semanticRouting: SemanticRouting;
  sessionAffinity?: boolean;
  sessionIdleSeconds: number;
  routingBackend: keyof typeof decisionBackends;
  ensemble: Ensemble;
};
type Props = {
  api: LlmApi;
  t: (key: MessageKey) => string;
  path: string;
  modelName: string;
  headroomOnly?: boolean;
  statefulResponses?: boolean;
  bridgeResponses?: boolean;
  primaryProviderId: string;
  fallbackPath: string;
  providers: readonly Provider[];
  models: readonly Model[];
  moreModels?: () => void;
  loadingModels: boolean;
  close: () => void;
  refresh: (message?: string) => void;
};

function policyView(raw: unknown, invalid: string): Policy {
  const value = raw as Policy;
  if (!Number.isSafeInteger(value?.version) || value.version < 0
    || !Number.isInteger(value.cache_ttl_seconds) || value.cache_ttl_seconds < 0
    || value.cache_ttl_seconds > MAX_TTL_SECONDS
    || (value.cache_scope !== undefined && value.cache_scope !== 'caller' && value.cache_scope !== 'team')
    || !(value.guardrails === null || (value.guardrails && Object.hasOwn(modes, value.guardrails.mode)
      && (value.guardrails.input_messages === undefined || Object.hasOwn(inputWindows, value.guardrails.input_messages))
      && Array.isArray(value.guardrails.rules) && value.guardrails.rules.length >= 1
      && value.guardrails.rules.length <= MAX_RULES
      && value.guardrails.rules.every((rule) => rule && Object.hasOwn(directions, rule.direction)
        && (rule.input_messages === undefined || Object.hasOwn(inputWindows, rule.input_messages))
        && Object.hasOwn(actions, rule.action)
        && validLocalRule(rule)))))
    throw new Error(invalid);
  const external = value.external_guardrails;
  if (external != null && !validInspector(external)) throw new Error(invalid);
  const headroom = value.headroom;
  if (headroom != null && !validHeadroom(headroom)) throw new Error(invalid);
  const semantic = value.semantic_cache;
  if (semantic != null && (typeof semantic.embedding_model_id !== 'string' || !semantic.embedding_model_id
    || !Number.isFinite(semantic.threshold) || semantic.threshold < minThreshold || semantic.threshold > 1
    || (semantic.include_history !== undefined && typeof semantic.include_history !== 'boolean')
    || (semantic.include_user_role !== undefined && typeof semantic.include_user_role !== 'boolean')
    || value.cache_ttl_seconds === 0)) throw new Error(invalid);
  const routing = value.semantic_routing;
  const ensemble = value.ensemble;
  if (routing != null && (ensemble != null || !validRoutingPolicy(routing))) throw new Error(invalid);
  if (ensemble != null && (!Array.isArray(ensemble.panel_provider_ids)
    || ensemble.panel_provider_ids.length < 1 || ensemble.panel_provider_ids.length > maxPanelSize
    || !ensemble.panel_provider_ids.every(validId)
    || new Set(ensemble.panel_provider_ids).size !== ensemble.panel_provider_ids.length
    || !validId(ensemble.judge_provider_id) || ensemble.panel_provider_ids.includes(ensemble.judge_provider_id)
    || (ensemble.stream_judge !== undefined && typeof ensemble.stream_judge !== 'boolean')
    || (ensemble.aggregate_usage !== undefined && typeof ensemble.aggregate_usage !== 'boolean')
    || !Number.isInteger(ensemble.min_successful) || ensemble.min_successful < 1
    || ensemble.min_successful > ensemble.panel_provider_ids.length)) throw new Error(invalid);
  return value;
}

function validRoutingPolicy(routing: SemanticRouting): boolean {
  const probability = (value: unknown): value is number =>
    typeof value === 'number' && Number.isFinite(value) && 0 <= value && value <= 1;
  if (!validId(routing.default_provider_id) || !Object.hasOwn(routingFailures, routing.failure_mode)) return false;
  const affinity = routing.session_affinity;
  if (affinity !== undefined && (!affinity || typeof affinity.enabled !== 'boolean'
    || !Number.isInteger(affinity.ttl_seconds) || affinity.ttl_seconds < 60 || affinity.ttl_seconds > 604800
    || Object.keys(affinity).some(key => key !== 'enabled' && key !== 'ttl_seconds'))) return false;
  const { classifier, routes } = routing;
  if (classifier != null) {
    return (classifier.type === 'gemini_decision' || classifier.type === 'jev')
      && validId(classifier.model_id) && probability(classifier.min_confidence)
      && Number.isInteger(classifier.timeout_ms) && classifier.timeout_ms >= 1 && classifier.timeout_ms <= 30000
      && Array.isArray(routes) && routes.length >= (classifier.type === 'gemini_decision' ? 2 : 1)
      && routes.length <= maxRoutingExamples
      && routes.every(route => !!route && /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$/.test(route.name)
        && typeof route.description === 'string' && !!route.description.trim()
        && route.description.length <= maxExampleLength && validId(route.provider_id))
      && new Set(routes.map(route => route.name)).size === routes.length;
  }
  return validId(routing.embedding_model_id) && probability(routing.threshold)
    && Array.isArray(routing.examples) && routing.examples.length >= 1 && routing.examples.length <= maxRoutingExamples
    && routing.examples.every(example => !!example && typeof example.text === 'string' && !!example.text
      && example.text.length <= maxExampleLength && validId(example.provider_id)
      && (example.threshold === undefined || probability(example.threshold)));
}


function requiresRefresh(error: unknown): error is ApiHttpError {
  return error instanceof ApiHttpError && [403, 404, 409].includes(error.status);
}

export function LlmChatPolicy({
  api, t, path, modelName, headroomOnly, primaryProviderId, fallbackPath, providers, models, moreModels, loadingModels, close, refresh,
  statefulResponses = false, bridgeResponses = false,
}: Props) {
  const [form] = Form.useForm<Fields>();
  const guardrailsEnabled = Form.useWatch('guardrails_enabled', form);
  const externalEnabled = Form.useWatch('externalEnabled', form);
  const externalBackend = Form.useWatch(['external', 'backend'], { form, preserve: true });
  const externalDirection = Form.useWatch(['external', 'direction'], { form, preserve: true });
  const project = Form.useWatch(['external', 'project_id'], { form, preserve: true });
  const lakeraBase = Form.useWatch(['external', 'lakera_base_url'], { form, preserve: true });
  const lakeraEnabled = externalBackend === 'lakera';
  const screening = isScreening(externalBackend);
  const selectedCategories = Form.useWatch(['external', 'categories'], { form, preserve: true });
  const selection = Form.useWatch('external', { form, preserve: true });
  const moderationEnabled = externalBackend === 'openai_moderation' || lakeraEnabled || screening;
  const extendedModeration = externalBackend === 'openai_moderation' && !!selection?.extended_moderation;
  const outputOnly = (lakeraEnabled || screening || extendedModeration) && externalDirection === 'output';
  const credentialMode = Form.useWatch('inspectorCredentialMode', form);
  const headroomEnabled = Form.useWatch('headroomEnabled', form);
  const retrieval = Form.useWatch(['headroom', 'ccr_retrieval'], form);
  const aggregateUsage = Form.useWatch(['headroom', 'aggregate_usage'], form);
  const headroomCredentialMode = Form.useWatch('headroomCredentialMode', form);
  const semanticEnabled = Form.useWatch('semanticEnabled', form);
  const ttl = Form.useWatch('cache_ttl_seconds', form);
  const routingMode = Form.useWatch('routingMode', form);
  const routingBackend = Form.useWatch('routingBackend', form) ?? 'embeddings';
  const sessionAffinity = Form.useWatch('sessionAffinity', form);
  const customRouting = !headroomOnly && (routingMode === 'semantic' || routingMode === 'ensemble');
  const panelIds = Form.useWatch(['ensemble', 'panel_provider_ids'], form) ?? [];
  const judgeId = Form.useWatch(['ensemble', 'judge_provider_id'], form);
  const active = useRef<AbortController | null>(null);
  const saving = useRef(false);
  const [callerCache, setCallerCache] = useState(false);
  const [version, setVersion] = useState<number>();
  const [storedInspector, setStoredInspector] = useState<InspectorView>();
  const previousService = storedService(storedInspector);
  const sameService = previousService !== undefined && previousService === externalBackend
    && (externalBackend !== 'openai_moderation' || (!!selection && sameModerationTarget(selection, storedInspector)))
    && (!lakeraEnabled || ((project ?? '') === storedProject(storedInspector)
      && (lakeraBase ?? '') === storedLakeraBase(storedInspector)))
    && (!screening || (!!storedInspector && !!selection
      && binding(externalBackend, selection) === binding(externalBackend, inspectorFields(storedInspector))));
  const [headroomBaseWithCredential, setHeadroomBaseWithCredential] = useState<string>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [fallbackIds, setFallbackIds] = useState<string[]>();
  const [routingError, setRoutingError] = useState('');
  const providerOptions = [primaryProviderId, ...(fallbackIds ?? [])].map((id) => ({
    value: id, label: providers.find((provider) => provider.id === id)?.name ?? id,
  }));
  const embeddingOptions = models.filter((model) => model.capability === 'embeddings').map((model) => ({
    value: model.id, label: model.name,
  }));
  const classifierOptions = models.filter(model => model.capability === 'semantic_classifier'
    && providers.some(provider => provider.id === model.provider_id
      && provider.adapter === (routingBackend === 'jev' ? 'typesafe' : 'google')))
    .map(model => ({ value: model.id, label: model.name }));
  const routingEmbeddingOptions = embeddingOptions.filter(({ value }) => {
    const model = models.find((entry) => entry.id === value);
    const provider = providers.find((entry) => entry.id === model?.provider_id);
    return !provider || provider.adapter === 'openai';
  });
  const options = (labels: Record<string, MessageKey>) =>
    Object.entries(labels).map(([value, label]) => ({ value, label: t(label) }));

  useEffect(() => {
    const controller = new AbortController();
    active.current = controller;
    saving.current = false;
    setVersion(undefined);
    setStoredInspector(undefined);
    setHeadroomBaseWithCredential(undefined);
    setBusy(false);
    setError('');
    void api(path, { signal: controller.signal, cache: 'no-store' }).then((raw) => {
      if (controller.signal.aborted) return;
      const value = policyView(raw, t('llmInvalidResponse'));
      setCallerCache(value.cache_scope === 'caller');
      const external = value.external_guardrails;
      setStoredInspector(external ?? undefined);
      const headroom = value.headroom;
      setHeadroomBaseWithCredential(headroom?.has_credential ? headroom.api_base : undefined);
      form.setFieldsValue({
        guardrails_enabled: value.guardrails !== null,
        mode: value.guardrails?.mode ?? 'monitor',
        input_messages: value.guardrails?.input_messages ?? 'all',
        rules: value.guardrails?.rules.map(localRuleFields) ?? [],
        cache_ttl_seconds: value.cache_ttl_seconds,
        externalEnabled: !!external,
        external: inspectorFields(external),
        inspectorCredentialMode: external && 'backend' in external && external.backend === 'presidio_pipeline'
          && !external.has_credential ? 'clear' : 'keep',
        inspectorCredential: undefined,
        headroomEnabled: !!headroom,
        headroom: headroomFields(headroom),
        headroomCredentialMode: 'keep',
        headroomCredential: undefined,
        semanticEnabled: !!value.semantic_cache,
        semantic: value.semantic_cache ?? { embedding_model_id: '', threshold: 0.98 },
        routingMode: value.semantic_routing ? 'semantic' : value.ensemble ? 'ensemble' : 'standard',
        routingBackend: value.semantic_routing?.classifier?.type ?? 'embeddings',
        sessionAffinity: value.semantic_routing?.session_affinity?.enabled,
        sessionIdleSeconds: value.semantic_routing?.session_affinity?.ttl_seconds ?? 3600,
        semanticRouting: value.semantic_routing ?? {
          embedding_model_id: '', default_provider_id: primaryProviderId, failure_mode: 'default',
          threshold: 0.8, examples: [],
        },
        ensemble: value.ensemble ?? { panel_provider_ids: [], judge_provider_id: '', min_successful: 1 },
      });
      setVersion(value.version);
    }).catch((cause) => {
      if (controller.signal.aborted) return;
      if (requiresRefresh(cause)) {
        close();
        refresh(cause.status === 409 ? t('llmConflict') : cause.message);
      } else {
        setError(cause instanceof ApiHttpError ? cause.message : t('llmInvalidResponse'));
      }
    });
    return () => controller.abort();
  }, [api, close, form, path, primaryProviderId, refresh, t]);

  useEffect(() => {
    setFallbackIds(undefined);
    setRoutingError('');
    if (!customRouting) return;
    const controller = new AbortController();
    void api(fallbackPath, { signal: controller.signal, cache: 'no-store' }).then((raw) => {
      if (controller.signal.aborted) return;
      const value = raw as { targets: { provider_id: string }[] };
      if (!Array.isArray(value?.targets) || value.targets.length > 2
        || value.targets.some((target) => !validId(target?.provider_id))) throw new Error();
      setFallbackIds(value.targets.map((target) => target.provider_id));
    }).catch((cause: unknown) => {
      if (controller.signal.aborted) return;
      if (requiresRefresh(cause)) {
        close();
        refresh(cause.status === 409 ? t('llmConflict') : cause.message);
      } else {
        setRoutingError(cause instanceof ApiHttpError ? cause.message : t('llmInvalidResponse'));
      }
    });
    return () => controller.abort();
  }, [api, close, customRouting, fallbackPath, refresh, t]);

  useEffect(() => {
    if (ttl === 0) form.setFieldValue('semanticEnabled', false);
  }, [form, ttl]);

  async function save(values: Fields) {
    const controller = active.current;
    if (version === undefined || !controller || controller.signal.aborted || saving.current
      || (!headroomOnly && values.routingMode !== 'standard' && fallbackIds === undefined)) return;
    const rules = (values.rules ?? []).map(localRulePayload);
    if (values.guardrails_enabled && rules.length === 0) {
      setError(t('llmGuardrailRequireRule'));
      return;
    }
    const external = !headroomOnly && values.externalEnabled
      ? inspectorPayload(values.external, storedInspector, values.inspectorCredentialMode, values.inspectorCredential)
      : null;
    if (typeof external === 'string') {
      setError(t(external));
      return;
    }
    if (values.headroomEnabled && values.routingMode === 'ensemble') {
      setError(t('llmHeadroomEnsemble'));
      return;
    }
    if (values.headroomEnabled && headroomBaseWithCredential
      && values.headroom.api_base !== headroomBaseWithCredential && values.headroomCredentialMode === 'keep') {
      setError(t('llmHeadroomEndpointCredential'));
      return;
    }
    saving.current = true;
    setBusy(true);
    setError('');
    const { default_provider_id, failure_mode, embedding_model_id, threshold, examples, classifier, routes } = values.semanticRouting ?? {};
    const session_affinity = values.sessionAffinity === undefined ? undefined
      : { enabled: values.sessionAffinity, ttl_seconds: values.sessionIdleSeconds ?? 3600 };
    const semanticRouting = values.routingBackend === 'embeddings'
      ? {
        default_provider_id, failure_mode, embedding_model_id, threshold, session_affinity,
        examples: examples?.map(example => ({ ...example, threshold: example.threshold ?? undefined })),
      }
      : { default_provider_id, failure_mode, classifier: { ...classifier, type: values.routingBackend }, routes, session_affinity };
    const payload = {
      version,
      guardrails: !headroomOnly && values.guardrails_enabled ? { mode: values.mode, rules, input_messages: values.input_messages } : null,
      cache_ttl_seconds: headroomOnly ? 0 : values.cache_ttl_seconds,
      external_guardrails: external,
      headroom: !values.headroomEnabled ? null : {
        ...headroomPayload(values.headroom, statefulResponses, bridgeResponses,
          !!(!headroomOnly && callerCache && values.cache_ttl_seconds > 0 && !values.semanticEnabled
            && values.routingMode === 'standard')),
        ...(values.headroomCredentialMode === 'replace' ? { credential: values.headroomCredential } : {}),
        ...(values.headroomCredentialMode === 'clear' ? { credential: null } : {}),
      },
      semantic_cache: !headroomOnly && values.cache_ttl_seconds > 0 && values.semanticEnabled ? values.semantic : null,
      semantic_routing: !headroomOnly && values.routingMode === 'semantic' ? semanticRouting : null,
      ensemble: !headroomOnly && values.routingMode === 'ensemble' ? values.ensemble : null,
    };
    try {
      await api(path, { method: 'PUT', signal: controller.signal, body: JSON.stringify(payload) });
      if (!controller.signal.aborted) close();
    } catch (cause) {
      if (controller.signal.aborted) return;
      if (requiresRefresh(cause)) {
        close();
        refresh(cause.status === 409 ? t('llmConflict') : cause.message);
      } else {
        setError(cause instanceof ApiHttpError ? cause.message : t('llmWriteFailed'));
      }
    } finally {
      if (!controller.signal.aborted) {
        saving.current = false;
        setBusy(false);
      }
    }
  }

  return <Modal
    title={t(headroomOnly ? 'llmHeadroomPolicy' : 'llmChatPolicy') + ' · ' + modelName}
    open
    cancelText={t('cancel')}
    okText={t('llmSaveChatPolicy')}
    okButtonProps={{ disabled: version === undefined || (customRouting && fallbackIds === undefined) }}
    confirmLoading={busy}
    onCancel={close}
    onOk={() => form.submit()}
  >
    {error && <Alert type="error" showIcon title={error} />}
    {version === undefined && !error && <Skeleton active />}
    <Form
      form={form}
      layout="vertical"
      hidden={version === undefined}
      disabled={busy || version === undefined}
      onValuesChange={(changed, values) => {
        const edit = changed.external;
        if (!edit) return;
        const fields = values.external;
        if (fields.backend === 'openai_moderation' && ('extended_moderation' in edit || 'moderation_endpoint' in edit)) {
          const keep = sameModerationTarget(fields, storedInspector);
          if ('extended_moderation' in edit) {
            form.setFieldsValue({ external: { direction: 'input', output_fail_open: false, fail_open: false } });
          }
          form.setFieldsValue({ inspectorCredential: undefined, inspectorCredentialMode: keep ? 'keep' : 'replace' });
          return;
        }
        const pipelineChanged = edit.presidio && ('analyzer_url' in edit.presidio || 'anonymizer_url' in edit.presidio);
        if (!pipelineChanged && !['region', 'endpoint', 'guardrail_id', 'guardrail_version'].some(key => Object.hasOwn(edit, key))) return;
        if (!isScreening(fields.backend)) return;
        const keep = previousService === fields.backend && storedInspector
          && binding(fields.backend, inspectorFields(storedInspector)) === binding(fields.backend, fields);
        form.setFieldsValue({ inspectorCredential: undefined,
          inspectorCredentialMode: keep ? 'keep' : fields.backend === 'presidio_pipeline' ? 'clear' : 'replace' });
      }}
      onFinish={(values) => void save(values)}
    >
      <Form.Item
        name="cache_ttl_seconds"
        hidden={headroomOnly}
        label={t('llmExactCacheTtl')}
        extra={t('llmExactCacheTtlHelp')}
        rules={[{ required: true, type: 'integer', min: 0, max: MAX_TTL_SECONDS }]}
      >
        <InputNumber min={0} max={MAX_TTL_SECONDS} precision={0} />
      </Form.Item>
      <Form.Item name="guardrails_enabled" hidden={headroomOnly} label={t('llmGuardrailEnable')} valuePropName="checked">
        <Switch />
      </Form.Item>
      {!headroomOnly && guardrailsEnabled && <>
        <Form.Item name="mode" label={t('llmGuardrailMode')} rules={[{ required: true }]}>
          <Select options={options(modes)} />
        </Form.Item>
        <Form.Item name="input_messages" label={t('llmGuardrailInputWindow')} extra={t('llmGuardrailInputWindowHelp')}
          rules={[{ required: true }]}>
          <Select options={options(inputWindows)} />
        </Form.Item>
        <Form.List name="rules">
          {(fields, { add, remove }) => <Space orientation="vertical" style={{ width: '100%' }}>
            {fields.map(({ key, name }) => <Card key={key} size="small">
              <Form.Item name={[name, 'matcher']} label={t('llmGuardrailMatcher')} rules={[{ required: true }]}>
                <Select options={options(guardrailMatchers)} />
              </Form.Item>
              <Form.Item noStyle shouldUpdate={(previous, current) => previous.rules?.[name]?.matcher !== current.rules?.[name]?.matcher
                || previous.rules?.[name]?.direction !== current.rules?.[name]?.direction}>
                {({ getFieldValue }) => {
                  const matcher = getFieldValue(['rules', name, 'matcher']);
                  const regex = matcher === 'regex';
                  const input = getFieldValue(['rules', name, 'direction']) !== 'output';
                  return <>
                    {matcher === 'pii' ? <Form.Item name={[name, 'pii']} label={t('llmGuardrailPii')}
                      extra={t('llmGuardrailPiiHelp')} rules={[{ required: true }]}>
                      <Select options={options(detectors)} />
                    </Form.Item> : <Form.Item name={[name, 'pattern']} label={t(regex ? 'llmGuardrailRegex' : 'llmGuardrailLiteral')}
                      extra={regex ? t('llmGuardrailRegexHelp') : undefined}
                      rules={[{ required: true, whitespace: true }]}>
                      <Input.TextArea rows={2} maxLength={MAX_LITERAL_LENGTH} />
                    </Form.Item>}
                    {regex && <Form.Item name={[name, 'firstCapture']} label={t('llmGuardrailFirstCapture')}
                      extra={t('llmGuardrailCaptureHelp')} valuePropName="checked">
                      <Switch />
                    </Form.Item>}
                    {matcher === 'literal' && <Form.Item name={[name, 'case_sensitive']} label={t('llmGuardrailCaseSensitive')} valuePropName="checked">
                      <Switch />
                    </Form.Item>}
                    {matcher === 'literal' && input && <Form.Item name={[name, 'join_messages']} label={t('llmGuardrailJoinMessages')}
                      extra={t('llmGuardrailJoinMessagesHelp')} valuePropName="checked">
                      <Switch />
                    </Form.Item>}
                  </>;
                }}
              </Form.Item>
              <Form.Item name={[name, 'direction']} label={t('llmGuardrailDirection')} rules={[{ required: true }]}>
                <Select options={options(directions)} />
              </Form.Item>
              <Form.Item name={[name, 'action']} label={t('llmGuardrailAction')} rules={[{ required: true }]}>
                <Select options={options(actions)} />
              </Form.Item>
              <Form.Item name={[name, 'input_messages']} label={t('llmGuardrailRuleWindow')}
                extra={t('llmGuardrailRuleWindowHelp')}>
                <Select allowClear placeholder={t('llmGuardrailInheritWindow')} options={options(inputWindows)} />
              </Form.Item>
              <Button danger onClick={() => remove(name)}>{t('llmDelete')}</Button>
            </Card>)}
            <Button disabled={fields.length >= MAX_RULES} onClick={() => add({ ...defaultRule })}>
              {t('llmGuardrailAddRule')}
            </Button>
          </Space>}
        </Form.List>
      </>}
      <Form.Item name="externalEnabled" hidden={headroomOnly} label={t('llmExternalGuardrailsEnable')} valuePropName="checked"
        extra={t('llmExternalGuardrailsEgress')}>
        <Switch />
      </Form.Item>
      {!headroomOnly && externalEnabled && <>
        <Form.Item name={['external', 'backend']} label={t('llmExternalGuardrailBackend')} rules={[{ required: true }]}>
          <Select options={options(inspectionServices)} onChange={(backend: InspectionService) => {
            form.setFieldsValue(changeInspector(backend, storedInspector));
          }} />
        </Form.Item>
        {externalBackend === 'openai_moderation' &&
          <Form.Item name={['external', 'extended_moderation']} label={t('llmModerationExtended')}
            extra={t('llmModerationExtendedHelp')} valuePropName="checked"><Switch /></Form.Item>}
        {extendedModeration && <>
          <Form.Item name={['external', 'moderation_endpoint']} label={t('llmModerationEndpoint')}
            extra={t('llmModerationEndpointHelp')} rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={2048} autoComplete="off" />
          </Form.Item>
          <Form.Item name={['external', 'moderation_model']} label={t('llmModerationModel')}
            rules={[{ required: true, pattern: moderationModel }]}>
            <Input maxLength={128} autoComplete="off" />
          </Form.Item>
          <Alert type="warning" showIcon title={t('llmModerationScoresHelp')} />
          <Form.List name={['external', 'moderation_thresholds']}>
            {(rows, {add,remove}) => <>
              {rows.map(({key,name}) => <Space key={key} align="start" wrap>
                <Form.Item name={[name, 'category']} label={t('llmModerationCategory')}
                  rules={[{ required: true, pattern: moderationCategory }]}>
                  <Input maxLength={64} autoComplete="off" placeholder="violence" />
                </Form.Item>
                <Form.Item name={[name, 'score']} label={t('llmModerationScore')}
                  rules={[{ required: true, type: 'number', min: 0, max: 1 }]}>
                  <InputNumber min={0} max={1} step={0.01} />
                </Form.Item>
                <Button danger onClick={() => remove(name)}>{t('llmDelete')}</Button>
              </Space>)}
              <Button disabled={rows.length >= 32} onClick={() => add({ category: '', score: 0.5 })}>
                {t('llmModerationAddCategory')}
              </Button>
            </>}
          </Form.List>
        </>}
        {lakeraEnabled && <Form.Item name={['external', 'mask_pii']} label={t('llmLakeraMask')}
          valuePropName="checked" extra={t('llmLakeraMaskHelp')}><Switch /></Form.Item>}
        {lakeraEnabled && <Form.Item name={['external', 'lakera_base_url']} label={t('llmLakeraBase')}
          extra={t('llmLakeraBaseHelp')}>
          <Input autoComplete="off" placeholder="https://api.lakera.ai" onChange={(event) => {
            const keep = previousService === 'lakera' && event.target.value === storedLakeraBase(storedInspector)
              && (project ?? '') === storedProject(storedInspector);
            form.setFieldsValue({ inspectorCredential: undefined, inspectorCredentialMode: keep ? 'keep' : 'replace' });
          }} />
        </Form.Item>}
        {lakeraEnabled && <Form.Item name={['external', 'project_id']} label={t('llmLakeraProject')}
          extra={t('llmLakeraProjectHelp')} rules={[{ pattern: lakeraProject, message: t('llmLakeraProjectInvalid') }]}>
          <Input autoComplete="off" onChange={(event) => {
            const keep = previousService === 'lakera' && event.target.value === storedProject(storedInspector)
              && (lakeraBase ?? '') === storedLakeraBase(storedInspector);
            form.setFieldsValue({ inspectorCredential: undefined, inspectorCredentialMode: keep ? 'keep' : 'replace' });
          }} />
        </Form.Item>}
        {screening && <>
          {externalBackend === 'presidio_pipeline' && <>
            <Form.Item name={['external','presidio','analyzer_url']} label={t('llmPipelineAnalyzer')}
              extra={t('llmPipelineHelp')} rules={[{ required: true, whitespace: true }]}>
              <Input maxLength={2048} autoComplete="off" placeholder="https://checks.example.org/analyzer" />
            </Form.Item>
            <Form.Item name={['external','presidio','anonymizer_url']} label={t('llmPipelineAnonymizer')}
              rules={[{ required: true, whitespace: true }]}>
              <Input maxLength={2048} autoComplete="off" placeholder="https://checks.example.org/anonymizer" />
            </Form.Item>
            <Space align="start" wrap>
              <Form.Item name={['external','presidio','language']} label={t('llmPresidioLanguage')}
                rules={[{ required: true, pattern: /^[a-z]{2}$/, message: t('llmPresidioLanguageInvalid') }]}>
                <Input maxLength={2} />
              </Form.Item>
              <Form.Item name={['external','presidio','score_threshold']} label={t('llmPipelineScore')}
                normalize={value => value ?? undefined} rules={[{ type: 'number', min: 0, max: 1 }]}>
                <InputNumber min={0} max={1} step={0.01} />
              </Form.Item>
              <Form.Item name={['external','presidio','operator']} label={t('llmPipelineOperator')} rules={[{ required: true }]}>
                <Select options={options({ replace: 'llmPipelineReplace', mask: 'llmPipelineMask',
                  redact: 'llmPipelineRedact', hash: 'llmPipelineHash' })} />
              </Form.Item>
              <Form.Item name={['external','presidio','default_action']} label={t('llmPipelineDefault')} rules={[{ required: true }]}>
                <Select options={options({ mask: 'llmGuardrailRedact', block: 'llmGuardrailBlock' })} />
              </Form.Item>
            </Space>
            <Form.List name={['external','presidio','entities']}>
              {(rows, { add, remove }) => <>
                {rows.map(({ key, name }) => <Space key={key} align="start" wrap>
                  <Form.Item name={[name,'type']} label={t('llmPresidioEntities')}
                    rules={[{ required: true, pattern: /^[A-Z][A-Z0-9_]{0,63}$/ }]}>
                    <Input maxLength={64} autoComplete="off" placeholder="EMAIL_ADDRESS" />
                  </Form.Item>
                  <Form.Item name={[name,'action']} label={t('llmGuardrailAction')}>
                    <Select allowClear placeholder={t('llmPipelineDefault')}
                      options={options({ mask: 'llmGuardrailRedact', block: 'llmGuardrailBlock' })} />
                  </Form.Item>
                  <Button danger onClick={() => remove(name)}>{t('llmDelete')}</Button>
                </Space>)}
                <Button disabled={rows.length >= 32} onClick={() => add({ type: '' })}>{t('llmPipelineAdd')}</Button>
              </>}
            </Form.List>
          </>}
          {(externalBackend === 'custom' || externalBackend.startsWith('azure_')) &&
            <Form.Item name={['external', 'endpoint']} label={t('llmScreenEndpoint')}
              extra={externalBackend === 'custom' ? t('llmScreenCustomHelp') : undefined} rules={[{ required: true, whitespace: true }]}>
              <Input maxLength={2048} autoComplete="off" placeholder={externalBackend === 'custom'
                ? 'https://checks.example.org/v1/review' : 'https://my-resource.cognitiveservices.azure.com'} />
            </Form.Item>}
          {externalBackend === 'custom' &&
            <Form.Item name={['external', 'include_model']} label={t('llmScreenModel')} valuePropName="checked">
              <Switch />
            </Form.Item>}
          {(externalBackend === 'bedrock' || externalBackend.startsWith('aliyun_')) &&
            <Form.Item name={['external', 'region']} label={t('llmScreenRegion')} extra={t('llmScreenSecrets')} rules={[{ required: true }]}>
              <Input autoComplete="off" placeholder={externalBackend === 'bedrock' ? 'us-east-1' : 'cn-shanghai'} />
            </Form.Item>}
          {externalBackend === 'bedrock' && <>
            <Form.Item name={['external', 'guardrail_id']} label={t('llmScreenGuardId')} rules={[{ required: true }]}>
              <Input maxLength={64} autoComplete="off" />
            </Form.Item>
            <Form.Item name={['external', 'guardrail_version']} label={t('llmScreenGuardVersion')} rules={[{ required: true }]}>
              <Input maxLength={8} autoComplete="off" placeholder="1" />
            </Form.Item>
          </>}
          {externalBackend === 'aliyun_ai_guardrail' &&
            <Form.Item name={['external', 'service_level']} label={t('llmScreenTier')} rules={[{ required: true }]}>
              <Select options={options({ basic: 'llmScreenBasic', pro: 'llmScreenPro' })} />
            </Form.Item>}
          {externalBackend === 'aliyun_text_moderation' &&
            <Form.Item name={['external', 'risk_level_threshold']} label={t('llmScreenRisk')} rules={[{ required: true }]}>
              <Select options={options({ low: 'llmScreenLow', medium: 'llmScreenMedium', high: 'llmScreenHigh' })} />
            </Form.Item>}
          {externalBackend === 'azure_content_safety_text_moderation' && <>
            <Form.Item name={['external', 'text_source']} label={t('llmScreenSource')} rules={[{ required: true }]}>
              <Select options={options({ concatenate_user_content: 'llmScreenUsers', concatenate_all_content: 'llmScreenAll' })} />
            </Form.Item>
            <Form.Item name={['external', 'categories']} label={t('llmScreenCategories')} rules={[{ required: true }]}>
              <Select mode="multiple" options={options(categoryLabels)} />
            </Form.Item>
            <Form.Item name={['external', 'output_type']} label={t('llmScreenScale')} rules={[{ required: true }]}>
              <Select options={options({ FourSeverityLevels: 'llmScreenLevels4', EightSeverityLevels: 'llmScreenLevels8' })} />
            </Form.Item>
            <Form.Item name={['external', 'severity_threshold']} label={t('llmScreenThreshold')} rules={[{ required: true }]}>
              <InputNumber min={0} max={7} precision={0} />
            </Form.Item>
            <Space wrap>{azureCategories.filter(name => selectedCategories?.includes(name)).map(name =>
              <Form.Item key={name} name={['external', 'severity_threshold_by_category', name]}
                label={t(categoryLabels[name]) + ' · ' + t('llmScreenOverride')}>
                <InputNumber min={0} max={7} precision={0} />
              </Form.Item>)}</Space>
            <Form.Item name={['external', 'blocklist_names']} label={t('llmScreenBlocklists')}>
              <Select mode="tags" maxCount={32} tokenSeparators={[',']} open={false} />
            </Form.Item>
            <Form.Item name={['external', 'halt_on_blocklist_hit']} label={t('llmScreenHalt')} valuePropName="checked">
              <Switch />
            </Form.Item>
          </>}
          {canRewrite(externalBackend) && <Form.Item name={['external', 'action']} label={t('llmGuardrailAction')} rules={[{ required: true }]}>
            <Select options={options(actions)} />
          </Form.Item>}
        </>}
        {(!moderationEnabled || lakeraEnabled || screening || extendedModeration) && <Form.Item name={['external', 'direction']}
          label={t('llmGuardrailDirection')} extra={lakeraEnabled ? t('llmLakeraOutputHelp') : (screening || extendedModeration) ? t('llmScreenDirections') : undefined}
          rules={[{ required: true }]}>
          <Select options={options(directions)} />
        </Form.Item>}
        {!moderationEnabled && <>
          <Form.Item name={['external', 'endpoint']} label={t('llmPresidioEndpoint')}
            rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={2048} placeholder="https://presidio.example/analyze" />
          </Form.Item>
          <Form.Item name={['external', 'action']} label={t('llmGuardrailAction')} rules={[{ required: true }]}>
            <Select options={options(actions)} />
          </Form.Item>
          <Form.Item name={['external', 'language']} label={t('llmPresidioLanguage')}
            rules={[{ required: true, pattern: /^[a-z]{2}$/, message: t('llmPresidioLanguageInvalid') }]}>
            <Input maxLength={2} />
          </Form.Item>
          <Form.Item name={['external', 'entities']} label={t('llmPresidioEntities')}
            rules={[{ validator: async (_, value: unknown[]) => {
              if (!Array.isArray(value) || !validEntities(value)) throw new Error(t('llmPresidioEntitiesInvalid'));
            } }]}>
            <Select mode="tags" placeholder="EMAIL_ADDRESS" tokenSeparators={[',']} maxCount={32} open={false} />
          </Form.Item>
        </>}
        {!outputOnly && <Form.Item name={['external', 'input_messages']}
          label={t(screening || extendedModeration ? 'llmScreenWindow' : lakeraEnabled ? 'llmLakeraInputWindow'
            : moderationEnabled ? 'llmModerationInputWindow' : 'llmPresidioInputWindow')}
          extra={t(screening || extendedModeration ? 'llmScreenWindowHelp' : lakeraEnabled ? 'llmLakeraInputWindowHelp'
            : moderationEnabled ? 'llmModerationInputWindowHelp' : 'llmPresidioInputWindowHelp')}
          rules={[{ required: true }]}>
          <Select options={options(inputWindows)} />
        </Form.Item>}
        <Form.Item name={['external', 'mode']} label={t('llmGuardrailMode')} rules={[{ required: true }]}>
          <Select options={options(modes)} />
        </Form.Item>
        {moderationEnabled && !outputOnly && <Form.Item name={['external', 'fail_open']} label={t(screening || extendedModeration ? 'llmScreenFailOpen' : lakeraEnabled ? 'llmLakeraFailOpen' : 'llmModerationFailOpen')}
          extra={t('llmModerationFailOpenHelp')} valuePropName="checked">
          <Switch />
        </Form.Item>}
        {(lakeraEnabled || screening || extendedModeration) && externalDirection !== 'input' && <Form.Item name={['external', 'output_fail_open']}
          label={t(screening || extendedModeration ? 'llmScreenFailOpenOut' : 'llmLakeraOutputFailOpen')} extra={t('llmLakeraOutputFailOpenHelp')} valuePropName="checked">
          <Switch />
        </Form.Item>}
        <Form.Item name={['external', 'timeout_ms']} label={t('llmPresidioTimeout')}
          rules={[{ required: true, type: 'integer', min: 50, max: screening || extendedModeration ? 5000 : 2000 }]}>
          <InputNumber min={50} max={screening || extendedModeration ? 5000 : 2000} precision={0} />
        </Form.Item>
        <Form.Item name="inspectorCredentialMode" label={t('llmPresidioCredential')}
          extra={sameService ? t('llmStored') : t('llmEmpty')} rules={[{ required: true }]}>
          <Select options={options(credentialModes).filter(({ value }) => {
            if (value === 'keep') return sameService || (!previousService && !moderationEnabled);
            return value !== 'clear' || !moderationEnabled || externalBackend === 'presidio_pipeline';
          })} />
        </Form.Item>
        {credentialMode === 'replace' &&
          <Form.Item key={lakeraEnabled ? project : externalBackend} name="inspectorCredential" label={t('llmPresidioReplacementCredential')} preserve={false}
            rules={[{ required: true, whitespace: true }]}>
            <Input.Password maxLength={8192} autoComplete="new-password" />
          </Form.Item>}
      </>}
      <Form.Item name="headroomEnabled" label={t('llmHeadroomEnable')} valuePropName="checked"
        extra={t('llmHeadroomEgress')}>
        <Switch />
      </Form.Item>
      {headroomEnabled && <>
        <Form.Item name={['headroom', 'api_base']} label={t('llmHeadroomBase')}
          rules={[{ required: true, whitespace: true }]}>
          <Input maxLength={2048} placeholder="https://headroom.example" />
        </Form.Item>
        <Form.Item name={['headroom', 'timeout_ms']} label={t('llmHeadroomTimeout')}
          rules={[{ required: true, type: 'integer', min: 1, max: 60000 }]}>
          <InputNumber min={1} max={60000} precision={0} />
        </Form.Item>
        <Form.Item name={['headroom', 'fail_open']} label={t('llmHeadroomFailOpen')} valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name={['headroom', 'turn_id_utf8']} label={t('llmHeadroomUtf8')}
          extra={t('llmHeadroomUtf8Help')} valuePropName="checked">
          <Switch />
        </Form.Item>
        {statefulResponses ? <Alert type="info" showIcon title={t('llmHeadroomStateful')} /> : <>
          <Form.Item name={['headroom', 'ccr_retrieval']} label={t('llmHeadroomCcr')}
            extra={t('llmHeadroomCcrHelp')} valuePropName="checked">
            <Switch />
          </Form.Item>
          {retrieval && <>
            {bridgeResponses && <Form.Item name={['headroom', 'bridge_retrieval']} label={t('llmHeadroomBridge')}
              extra={t('llmHeadroomBridgeHelp')} valuePropName="checked">
              <Switch />
            </Form.Item>}
            <Form.Item name={['headroom', 'aggregate_usage']} label={t('llmHeadroomAggregateUsage')}
              extra={t('llmHeadroomAggregateHelp')} valuePropName="checked">
              <Switch />
            </Form.Item>
            {aggregateUsage && <Form.Item name={['headroom', 'estimate_missing_usage']} label={t('llmHeadroomEstimate')}
              extra={t('llmHeadroomEstimateHelp')} valuePropName="checked">
              <Switch />
            </Form.Item>}
            {aggregateUsage && !headroomOnly && callerCache && !!ttl && !semanticEnabled && routingMode === 'standard'
              && <Form.Item name={['headroom', 'cache_retrieval']} label={t('llmHeadroomCache')}
                extra={t('llmHeadroomCacheHelp')} valuePropName="checked">
                <Switch />
              </Form.Item>}
            <Form.Item name={['headroom', 'affinity_header']} label={t('llmHeadroomAffinity')}
              extra={t('llmHeadroomAffinityHelp')} valuePropName="checked">
              <Switch />
            </Form.Item>
          </>}
        </>}
        <Form.Item name="headroomCredentialMode" label={t('llmHeadroomCredential')}
          extra={headroomBaseWithCredential ? t('llmStored') : t('llmEmpty')}>
          <Select options={options(credentialModes)} />
        </Form.Item>
        {headroomCredentialMode === 'replace' &&
          <Form.Item name="headroomCredential" label={t('llmHeadroomReplacementCredential')} preserve={false}
            rules={[{ required: true, whitespace: true }]}>
            <Input.Password maxLength={8192} autoComplete="new-password" />
          </Form.Item>}
      </>}
      <Form.Item name="semanticEnabled" hidden={headroomOnly} label={t('llmSemanticCacheEnable')} valuePropName="checked"
        extra={t('llmSemanticCacheEgress')}>
        <Switch disabled={!ttl} />
      </Form.Item>
      {!headroomOnly && semanticEnabled && !!ttl && <>
        <Form.Item name={['semantic', 'embedding_model_id']} label={t('llmSemanticCacheModel')}
          rules={[{ required: true }]}>
          <Select showSearch={{ optionFilterProp: 'label' }} loading={loadingModels}
            options={embeddingOptions} />
        </Form.Item>
        {moreModels && <Button loading={loadingModels} onClick={moreModels}>{t('llmMore')}</Button>}
        <Form.Item name={['semantic', 'threshold']} label={t('llmSemanticCacheThreshold')}
          rules={[{ required: true, type: 'number', min: minThreshold, max: 1 }]}>
          <InputNumber min={minThreshold} max={1} step={0.005} precision={3} />
        </Form.Item>
        <Form.Item name={['semantic', 'include_user_role']} label={t('llmSemanticCacheUserRole')}
          extra={t('llmSemanticCacheUserRoleHelp')} valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name={['semantic', 'include_history']} label={t('llmSemanticCacheHistory')}
          extra={t('llmSemanticCacheHistoryHelp')} valuePropName="checked">
          <Switch />
        </Form.Item>
      </>}
      <Form.Item name="routingMode" hidden={headroomOnly} label={t('llmChatRoutingMode')}
        extra={customRouting ? t('llmChatRoutingCacheBypass') : undefined} rules={[{ required: true }]}>
        <Select options={options(routingModes)} />
      </Form.Item>
      {customRouting && routingError && <Alert type="error" showIcon title={routingError} />}
      {customRouting && fallbackIds === undefined && !routingError && <Skeleton active />}
      {!headroomOnly && routingMode === 'semantic' && fallbackIds !== undefined && <>
        <Form.Item name="sessionAffinity" label={t('llmRoutingSessionAffinity')} valuePropName="checked"
          extra={t('llmRoutingSessionHelp')}>
          <Switch />
        </Form.Item>
        <Form.Item name="sessionIdleSeconds" hidden={!sessionAffinity} label={t('llmRoutingSessionTimeout')}
          rules={[{ required: !!sessionAffinity, type: 'integer', min: 60, max: 604800 }]}>
          <InputNumber min={60} max={604800} precision={0} />
        </Form.Item>
        <Form.Item name="routingBackend" label={t('llmRoutingBackend')} rules={[{ required: true }]}>
          <Select options={options(decisionBackends)} onChange={() =>
            form.setFieldValue(['semanticRouting', 'classifier', 'model_id'], undefined)} />
        </Form.Item>
        {routingBackend === 'embeddings' ? <>
        <Form.Item name={['semanticRouting', 'embedding_model_id']} label={t('llmSemanticCacheModel')}
          extra={t('llmChatRoutingEmbeddingEgress')} rules={[{ required: true }]}>
          <Select showSearch={{ optionFilterProp: 'label' }} loading={loadingModels} options={routingEmbeddingOptions} />
        </Form.Item>
        {moreModels && <Button loading={loadingModels} onClick={moreModels}>{t('llmMore')}</Button>}
        <Form.Item name={['semanticRouting', 'threshold']} label={t('llmSemanticCacheThreshold')}
          rules={[{ required: true, type: 'number', min: 0, max: 1 }]}>
          <InputNumber min={0} max={1} step={0.01} />
        </Form.Item>
        </> : <>
          <Form.Item name={['semanticRouting', 'classifier', 'model_id']} label={t('llmCapabilitySemanticClassifier')}
            extra={t('llmRoutingClassifierEgress')} rules={[{ required: true }]}>
            <Select showSearch={{ optionFilterProp: 'label' }} loading={loadingModels} options={classifierOptions} />
          </Form.Item>
          {moreModels && <Button loading={loadingModels} onClick={moreModels}>{t('llmMore')}</Button>}
          <Form.Item name={['semanticRouting', 'classifier', 'min_confidence']} label={t('llmRoutingClassifierConfidence')}
            initialValue={0.5} rules={[{ required: true, type: 'number', min: 0, max: 1 }]}>
            <InputNumber min={0} max={1} step={0.01} />
          </Form.Item>
          <Form.Item name={['semanticRouting', 'classifier', 'timeout_ms']} label={t('llmRoutingClassifierTimeout')}
            initialValue={3000} rules={[{ required: true, type: 'integer', min: 1, max: 30000 }]}>
            <InputNumber min={1} max={30000} precision={0} />
          </Form.Item>
        </>}
        <Form.Item name={['semanticRouting', 'default_provider_id']} label={t('llmChatRoutingDefaultProvider')}
          rules={[{ required: true }]}>
          <Select options={providerOptions} />
        </Form.Item>
        <Form.Item name={['semanticRouting', 'failure_mode']} label={t('llmChatRoutingEmbeddingFailure')}
          rules={[{ required: true }]}>
          <Select options={options(routingFailures)} />
        </Form.Item>
        {routingBackend === 'embeddings' ?         <Form.List name={['semanticRouting', 'examples']} rules={[{ validator: async (_, examples: unknown[]) => {
          if (!Array.isArray(examples) || examples.length < 1 || examples.length > maxRoutingExamples)
            throw new Error(t('llmChatRoutingRequireExample'));
        } }]}>
          {(fields, { add, remove }, { errors }) => <Space orientation="vertical" style={{ width: '100%' }}>
            {fields.map(({ key, name }) => <Card key={key} size="small">
              <Form.Item name={[name, 'text']} label={t('llmChatRoutingExampleText')}
                rules={[{ required: true, max: maxExampleLength }]}>
                <Input.TextArea rows={2} maxLength={maxExampleLength} />
              </Form.Item>
              <Form.Item name={[name, 'threshold']} label={t('llmChatRoutingExampleThreshold')}
                extra={t('llmChatRoutingExampleInherit')} rules={[{ type: 'number', min: 0, max: 1 }]}>
                <InputNumber min={0} max={1} step={0.01} />
              </Form.Item>
              <Form.Item name={[name, 'provider_id']} label={t('llmProvider')} rules={[{ required: true }]}>
                <Select options={providerOptions} />
              </Form.Item>
              <Button danger onClick={() => remove(name)}>{t('llmDelete')}</Button>
            </Card>)}
            <Button disabled={fields.length >= maxRoutingExamples} onClick={() => add({ text: '' })}>
              {t('llmChatRoutingAddExample')}
            </Button>
            <Form.ErrorList errors={errors} />
          </Space>}
        </Form.List>
 : <Form.List name={['semanticRouting', 'routes']}>
          {(fields, { add, remove }) => <Space orientation="vertical" style={{ width: '100%' }}>
            {fields.map(({ key, name }) => <Card key={key} size="small">
              <Form.Item name={[name, 'name']} label={t('llmRoutingClassifierRouteName')}
                rules={[{ required: true, pattern: /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$/ }]}>
                <Input maxLength={64} />
              </Form.Item>
              <Form.Item name={[name, 'description']} label={t('llmRoutingClassifierDescription')}
                rules={[{ required: true, whitespace: true, max: maxExampleLength }]}>
                <Input.TextArea rows={2} maxLength={maxExampleLength} />
              </Form.Item>
              <Form.Item name={[name, 'provider_id']} label={t('llmProvider')} rules={[{ required: true }]}>
                <Select options={providerOptions} />
              </Form.Item>
              <Button danger onClick={() => remove(name)}>{t('llmDelete')}</Button>
            </Card>)}
            <Button disabled={fields.length >= maxRoutingExamples} onClick={() => add({ name: '', description: '' })}>
              {t('llmRoutingClassifierAddRoute')}
            </Button>
          </Space>}
        </Form.List>}
      </>}
      {!headroomOnly && routingMode === 'ensemble' && fallbackIds !== undefined && <>
        <Form.Item name={['ensemble', 'panel_provider_ids']} label={t('llmChatEnsemblePanel')}
          extra={t('llmChatEnsembleEgress')}
          rules={[{ required: true, type: 'array', min: 1, max: maxPanelSize }]}>
          <Select mode="multiple" maxCount={maxPanelSize}
            options={providerOptions.filter(({ value }) => value !== judgeId)} />
        </Form.Item>
        <Form.Item name={['ensemble', 'judge_provider_id']} label={t('llmChatEnsembleJudge')}
          rules={[{ required: true }]}>
          <Select options={providerOptions.filter(({ value }) => !panelIds.includes(value))} />
        </Form.Item>
        <Form.Item name={['ensemble', 'min_successful']} label={t('llmChatEnsembleRequired')}
          rules={[{ required: true, type: 'integer', min: 1, max: Math.max(1, panelIds.length) }]}>
          <InputNumber min={1} max={Math.max(1, panelIds.length)} precision={0} />
        </Form.Item>
        <Form.Item name={['ensemble', 'stream_judge']} label={t('llmChatEnsembleStreamJudge')}
          valuePropName="checked" extra={t('llmChatEnsembleStreamHelp')}>
          <Switch aria-label={t('llmChatEnsembleStreamJudge')} />
        </Form.Item>
        <Form.Item name={['ensemble', 'aggregate_usage']} label={t('llmChatEnsembleAggregateUsage')}
          valuePropName="checked" extra={t('llmChatEnsembleAggregateHelp')}>
          <Switch aria-label={t('llmChatEnsembleAggregateUsage')} />
        </Form.Item>
      </>}
    </Form>
  </Modal>;
}
