const screeningServices = {
  presidio_pipeline: 'llmPresidioPipelineBackend',
  azure_content_safety: 'llmShieldBackend', azure_content_safety_text_moderation: 'llmAzureSafetyBackend',
  bedrock: 'llmBedrockGuardBackend', aliyun_text_moderation: 'llmAliyunSafetyBackend',
  aliyun_ai_guardrail: 'llmAliyunAiBackend', custom: 'llmCustomGuardBackend',
} as const;
export type ScreeningService = keyof typeof screeningServices;
export function isScreening(value: string): value is ScreeningService {
  return Object.hasOwn(screeningServices, value);
}
export const azureCategories = ['Hate', 'Sexual', 'SelfHarm', 'Violence'] as const;
type Category = typeof azureCategories[number];
type Pipeline = {
  analyzer_url: string; anonymizer_url: string; language: string;
  operator: 'replace' | 'redact' | 'mask' | 'hash'; default_action: 'mask' | 'block';
  score_threshold?: number; entities: { type: string; action?: 'mask' | 'block' }[];
};
type ScreeningOptions = {
  include_model?: boolean;
  presidio?: Pipeline;
  endpoint?: string; region?: string; guardrail_id?: string; guardrail_version?: string;
  service_level?: 'basic' | 'pro'; risk_level_threshold?: 'low' | 'medium' | 'high';
  output_type?: 'FourSeverityLevels' | 'EightSeverityLevels'; severity_threshold?: number;
  severity_threshold_by_category?: Partial<Record<Category, number>>; categories?: Category[];
  blocklist_names?: string[]; halt_on_blocklist_hit?: boolean;
  text_source?: 'concatenate_user_content' | 'concatenate_all_content';
};
type Screening = ScreeningOptions & {
  backend: ScreeningService; direction: Presidio['direction']; action: Presidio['action'];
  fail_open?: boolean; output_fail_open?: boolean;
};

export function canRewrite(backend: InspectionService) {
  return backend === 'presidio_pipeline' || backend === 'custom' || backend === 'bedrock' || backend === 'aliyun_ai_guardrail';
}

function optionsFor(backend: ScreeningService, fields: ScreeningOptions): ScreeningOptions {
  const { endpoint, region, guardrail_id, guardrail_version, service_level, risk_level_threshold } = fields;
  switch (backend) {
    case 'presidio_pipeline': return { presidio: fields.presidio ?? {
      analyzer_url: '', anonymizer_url: '', language: 'en', operator: 'replace', default_action: 'mask', entities: [],
    } };
    case 'custom': return { endpoint, ...(fields.include_model === true ? { include_model: true } : {}) };
    case 'azure_content_safety': return { endpoint };
    case 'bedrock': return { region, guardrail_id, guardrail_version };
    case 'aliyun_ai_guardrail': return { region, service_level: service_level ?? 'pro' };
    case 'aliyun_text_moderation': return { region, risk_level_threshold: risk_level_threshold ?? 'high' };
    case 'azure_content_safety_text_moderation': {
      const categories = fields.categories ?? [...azureCategories];
      const selected = Object.entries(fields.severity_threshold_by_category ?? {})
        .filter(([name, value]) => value != null && categories.some(c => c === name));
      return { endpoint, categories, severity_threshold_by_category: Object.fromEntries(selected),
        severity_threshold: fields.severity_threshold ?? 2, blocklist_names: fields.blocklist_names ?? [],
        output_type: fields.output_type ?? 'FourSeverityLevels', text_source: fields.text_source ?? 'concatenate_user_content',
        halt_on_blocklist_hit: fields.halt_on_blocklist_hit ?? false };
    }
  }
}

function validTarget(service: ScreeningService, fields: ScreeningOptions): boolean {
  const { endpoint, region } = fields;
  switch (service) {
    case 'presidio_pipeline': return validPipeline(fields.presidio);
    case 'custom': {
      if (fields.include_model !== undefined && typeof fields.include_model !== 'boolean') return false;
      if (typeof endpoint !== 'string' || endpoint.length > 2048 || !/^https:\/\/[^\s?#@]+$/.test(endpoint)) return false;
      try { return !!new URL(endpoint).hostname; } catch { return false; }
    }
    case 'bedrock':
      return typeof region === 'string' && /^[a-z]{2}(-gov)?-[a-z]{2,16}-[1-9][0-9]?$/.test(region)
        && typeof fields.guardrail_id === 'string' && /^[a-z0-9]{1,64}$/.test(fields.guardrail_id)
        && typeof fields.guardrail_version === 'string' && /^(DRAFT|[1-9][0-9]{0,7})$/.test(fields.guardrail_version);
    case 'aliyun_text_moderation': case 'aliyun_ai_guardrail':
      return typeof region === 'string' && /^[a-z]{2}-[a-z][a-z0-9-]{0,31}$/.test(region)
        && (service === 'aliyun_ai_guardrail' ? ['basic', 'pro'].includes(fields.service_level ?? '')
          : ['low', 'medium', 'high'].includes(fields.risk_level_threshold ?? ''));
    default:
      return typeof endpoint === 'string' && /^https:\/\/[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.cognitiveservices\.azure\.com$/.test(endpoint)
        && (service === 'azure_content_safety' || validAzure(fields));
  }
}

function validBase(endpoint: string) {
  return validTarget('custom', { endpoint }) && !endpoint.includes('%') && !endpoint.includes('\\')
    && !endpoint.slice(8).includes('//') && !/(?:^|\/)\.{1,2}(?:\/|$)/.test(endpoint) && new URL(endpoint).port !== '0';
}

function validPipeline(settings?: Pipeline): settings is Pipeline {
  if (!settings || typeof settings !== 'object' || Object.keys(settings).some(key => !['analyzer_url','anonymizer_url',
    'language','operator','default_action','score_threshold','entities'].includes(key))) return false;
  const { analyzer_url, anonymizer_url, language, operator, default_action, score_threshold, entities } = settings;
  return validBase(analyzer_url) && validBase(anonymizer_url)
    && typeof language === 'string' && /^[a-z]{2}$/.test(language)
    && ['mask','block'].includes(default_action) && ['replace','mask','redact','hash'].includes(operator)
    && (score_threshold === undefined || (Number.isFinite(score_threshold) && score_threshold >= 0 && score_threshold <= 1))
    && Array.isArray(entities) && entities.length <= 32
    && entities.every(entry => !!entry && typeof entry === 'object' && Object.keys(entry).every(k => k === 'type' || k === 'action')
      && (entry.action === undefined || ['mask','block'].includes(entry.action)))
    && (!entities.length || validEntities(entities.map(entry => entry.type)));
}

function validAzure(fields: ScreeningOptions) {
  const severity = (n: unknown) => typeof n === 'number' && Number.isInteger(n) && n >= 0 && n <= 7;
  const { categories, severity_threshold_by_category: overrides, blocklist_names: lists } = fields;
  return severity(fields.severity_threshold) && Array.isArray(categories) && categories.length > 0
    && categories.every(c => azureCategories.includes(c)) && new Set(categories).size === categories.length
    && typeof overrides === 'object' && !!overrides && !Array.isArray(overrides)
    && Object.entries(overrides).every(([n, v]) => categories.some(c => c === n) && severity(v))
    && Array.isArray(lists) && lists.length <= 32 && lists.every(item => typeof item === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(item))
    && new Set(lists).size === lists.length && typeof fields.halt_on_blocklist_hit === 'boolean'
    && ['FourSeverityLevels', 'EightSeverityLevels'].includes(fields.output_type ?? '')
    && ['concatenate_user_content', 'concatenate_all_content'].includes(fields.text_source ?? '');
}

export function binding(backend: ScreeningService, fields: ScreeningOptions) {
  if (backend === 'presidio_pipeline') return JSON.stringify([fields.presidio?.analyzer_url, fields.presidio?.anonymizer_url]);
  if (backend === 'bedrock') return JSON.stringify([fields.region, fields.guardrail_id, fields.guardrail_version]);
  return backend.startsWith('aliyun_') ? fields.region : fields.endpoint;
}

const sharedKeys = ['backend', 'direction', 'action', 'mode', 'timeout_ms', 'input_messages', 'has_credential', 'fail_open', 'output_fail_open'];
function validScreening(value: Common & Screening & { has_credential: boolean }): boolean {
  if (value.backend === 'presidio_pipeline') {
    if (!validPipeline(value.presidio)) return false;
    if (value.has_credential && new URL(value.presidio.analyzer_url).origin !== new URL(value.presidio.anonymizer_url).origin) return false;
  } else if (!value.has_credential) return false;
  return (value.action === 'block' || (canRewrite(value.backend) && value.action === 'redact'))
    && ['input', 'output', 'both'].includes(value.direction)
    && (value.direction !== 'output' || !('input_messages' in value || 'fail_open' in value))
    && (!('fail_open' in value) || typeof value.fail_open === 'boolean')
    && (!('output_fail_open' in value) || (value.direction !== 'input' && typeof value.output_fail_open === 'boolean'))
    && validTarget(value.backend, value)
    && Object.keys(value).every(k => sharedKeys.includes(k) || Object.hasOwn(optionsFor(value.backend, value), k));
}

export const inspectionServices = { ...screeningServices, presidio: 'llmPresidioBackend', openai_moderation: 'llmModerationBackend', lakera: 'llmLakeraBackend' } as const;
export const inputWindows = { all: 'llmGuardrailAllMessages', latest_turn: 'llmGuardrailLatestTurn' } as const;
export const credentialModes = { keep: 'llmKeep', replace: 'llmReplace', clear: 'llmClear' } as const;
export type InspectionService = keyof typeof inspectionServices;

export const lakeraProject = /^project-[A-Za-z0-9_-]{1,120}$/;
const validProject = (value: unknown) => typeof value === 'string' && lakeraProject.test(value);

type Common = {
  mode: 'monitor' | 'enforce';
  timeout_ms: number;
  input_messages?: keyof typeof inputWindows;
};
type Presidio = {
  endpoint: string;
  direction: 'input' | 'output' | 'both';
  action: 'block' | 'redact';
  language: string;
  entities: string[];
};
type ModerationSettings = {
  endpoint: string; model: string; category_thresholds: Record<string,number>;
};
type ModerationEditor = {
  extended_moderation?: boolean; moderation_endpoint?: string; moderation_model?: string;
  moderation_thresholds?: { category: string; score: number }[];
};

export const moderationCategory = /^[a-z][a-z0-9_/-]{0,63}$/;
export const moderationModel = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
function moderationFields(stored?: InspectorView) {
  const advanced = stored && 'backend' in stored && stored.backend === 'openai_moderation' ? stored.moderation : undefined;
  return {
    extended_moderation: !!advanced,
    moderation_endpoint: advanced?.endpoint ?? 'https://api.openai.com/v1',
    moderation_model: advanced?.model ?? 'omni-moderation-latest',
    moderation_thresholds: Object.entries(advanced?.category_thresholds ?? {}).map(([category,score])=>({ category,score })),
  };
}

function validModeration(settings: ModerationSettings) {
  if (!settings || typeof settings !== 'object' || Object.keys(settings).some(k => !['endpoint','model','category_thresholds'].includes(k))) return false;
  const { endpoint, model, category_thresholds: scores } = settings;
  return validBase(endpoint) && typeof model === 'string' && moderationModel.test(model) && !!scores && typeof scores === 'object'
    && !Array.isArray(scores) && Object.keys(scores).length <= 32
    && Object.entries(scores).every(([name,score])=>moderationCategory.test(name) && Number.isFinite(score) && score>=0 && score<=1);
}

export function sameModerationTarget(fields: ModerationEditor, stored?: InspectorView) {
  if (!stored || !('backend' in stored) || stored.backend !== 'openai_moderation') return false;
  if (!fields.extended_moderation) return !stored.moderation;
  return !!stored.moderation && fields.moderation_endpoint === stored.moderation.endpoint;
}

type Moderation = {
  moderation?: ModerationSettings;
  backend: 'openai_moderation' | 'lakera';
  mask_pii?: boolean;
  direction: Presidio['direction'];
  project_id?: string;
  lakera_base_url?: string;
  output_fail_open?: boolean;
  action: Presidio['action'];
  fail_open?: boolean;
};

export type InspectorView = Common & { has_credential: boolean } & (Presidio | Moderation | Screening);
export type InspectorFields = Required<Common> & Presidio & ScreeningOptions & ModerationEditor & { backend: InspectionService; project_id: string; lakera_base_url?: string; mask_pii?: boolean; fail_open: boolean; output_fail_open: boolean };

export function validEntities(entities: unknown[]): boolean {
  return entities.length >= 1 && entities.length <= 32 && new Set(entities).size === entities.length
    && entities.every((entity) => typeof entity === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(entity));
}

function validLakeraBase(base: unknown): base is string {
  return typeof base === 'string' && base.replace(/\/$/, '').length + '/v2/guard'.length <= 2048 && validBase(base);
}

export function validInspector(value: InspectorView): boolean {
  if (typeof value !== 'object' || !value || !['monitor', 'enforce'].includes(value.mode)
    || !Number.isInteger(value.timeout_ms) || value.timeout_ms < 50 || value.timeout_ms > ('backend' in value && (isScreening(value.backend) || 'moderation' in value) ? 5000 : 2000)
    || typeof value.has_credential !== 'boolean' || 'credential' in value
    || (value.input_messages !== undefined
      && (typeof value.input_messages !== 'string' || !Object.hasOwn(inputWindows, value.input_messages)))) return false;
  if ('presidio' in value && (!('backend' in value) || value.backend !== 'presidio_pipeline')) return false;
  if ('moderation' in value && (!('backend' in value) || value.backend !== 'openai_moderation'
    || !value.moderation || !validModeration(value.moderation))) return false;
  if ('lakera_base_url' in value && (!('backend' in value) || value.backend !== 'lakera'
    || !validLakeraBase(value.lakera_base_url))) return false;
  if ('project_id' in value && (!('backend' in value) || value.backend !== 'lakera' || !validProject(value.project_id))) return false;
  if ('backend' in value) {
    if (isScreening(value.backend)) return validScreening(value as Common & Screening & { has_credential: boolean });
    const masking = value.backend === 'lakera' && value.mask_pii === true;
    if (value.action !== (masking ? 'redact' : 'block') || ('mask_pii' in value && !masking)
      || !value.has_credential
      || (value.fail_open !== undefined && typeof value.fail_open !== 'boolean')
      || 'endpoint' in value || 'model' in value || 'language' in value || 'entities' in value) return false;
    if (value.backend === 'openai_moderation') {
      if (!value.moderation) return value.direction === 'input' && !('output_fail_open' in value);
      return ['input','output','both'].includes(value.direction)
        && Object.keys(value).every(key => key === 'moderation' || sharedKeys.includes(key))
        && (value.direction !== 'output' || !('input_messages' in value || 'fail_open' in value))
        && (!('output_fail_open' in value) || (value.direction !== 'input' && typeof value.output_fail_open === 'boolean'));
    }
    return value.backend === 'lakera' && ['input', 'output', 'both'].includes(value.direction)
      && (value.direction !== 'output' || !('input_messages' in value || 'fail_open' in value))
      && (!('output_fail_open' in value) || (value.direction !== 'input' && typeof value.output_fail_open === 'boolean'));
  }
  return typeof value.endpoint === 'string' && !!value.endpoint.trim() && value.endpoint.length <= 2048
    && ['input', 'output', 'both'].includes(value.direction) && ['block', 'redact'].includes(value.action)
    && typeof value.language === 'string' && /^[a-z]{2}$/.test(value.language)
    && Array.isArray(value.entities) && validEntities(value.entities) && !('fail_open' in value || 'output_fail_open' in value);
}

export function inspectorFields(value?: InspectorView | null): InspectorFields {
  const defaults: InspectorFields = {
    ...moderationFields(value ?? undefined),
    backend: 'presidio', project_id: '', lakera_base_url: '', fail_open: false, output_fail_open: false, input_messages: value?.input_messages ?? 'all',
    mode: value?.mode ?? 'monitor', timeout_ms: value?.timeout_ms ?? 500,
    endpoint: '', direction: 'input', action: 'redact', language: 'en', entities: [],
  };
  if (!value) return defaults;
  if ('backend' in value) return {
    ...defaults, ...(isScreening(value.backend) ? optionsFor(value.backend, value as Screening) : {}),
    backend: value.backend, action: value.action, direction: value.direction, project_id: storedProject(value),
    lakera_base_url: storedLakeraBase(value),
    mask_pii: value.backend === 'lakera' && value.mask_pii === true,
    fail_open: value.fail_open ?? false, output_fail_open: value.output_fail_open ?? false,
  };
  const { endpoint, direction, action, language, entities } = value;
  return { ...defaults, endpoint, direction, action, language, entities };
}

export function storedService(stored?: InspectorView): InspectionService | undefined {
  if (!stored?.has_credential) return undefined;
  return 'backend' in stored ? stored.backend : 'presidio';
}

export function storedLakeraBase(view?: InspectorView) {
  return view && 'backend' in view && view.backend === 'lakera' ? view.lakera_base_url ?? '' : '';
}

export function storedProject(view?: InspectorView) {
  return view && 'backend' in view && view.backend === 'lakera' ? view.project_id ?? '' : '';
}

// Uncommitted plaintext belongs only to the service for which the operator entered it.
export function changeInspector(backend: InspectionService, stored?: InspectorView) {
  const previous = storedService(stored);
  const mode = previous === backend ? 'keep' : backend === 'presidio' || backend === 'presidio_pipeline' ? 'clear' : 'replace';
  const service = isScreening(backend) && stored && 'backend' in stored && stored.backend === backend ? stored as Screening : undefined;
  return { inspectorCredential: undefined, inspectorCredentialMode: mode, external: {
    include_model: false, endpoint: '', region: '', guardrail_id: '', guardrail_version: '', action: backend === 'presidio' ? 'redact' : 'block',
    ...(isScreening(backend) ? optionsFor(backend, service ?? {}) : {}),
    ...moderationFields(backend === 'openai_moderation' ? stored : undefined),
    lakera_base_url: backend === 'lakera' ? storedLakeraBase(stored) : '',
    backend, mask_pii: false, project_id: backend === 'lakera' ? storedProject(stored) : '', direction: 'input', fail_open: false, output_fail_open: false,
  } } as const;
}

export function inspectorPayload(fields: InspectorFields, stored: InspectorView | undefined,
  operation: keyof typeof credentialModes, replacement?: string) {
  const { backend, mode, timeout_ms, input_messages } = fields;
  const moderation = backend !== 'presidio';
  const previous = storedService(stored);
  const advanced = backend === 'openai_moderation' && fields.extended_moderation === true;
  const outputOnly = (backend === 'lakera' || isScreening(backend) || advanced) && fields.direction === 'output';
  if ((!outputOnly && !['all', 'latest_turn'].includes(input_messages)) || !Object.hasOwn(inspectionServices, backend)
    || !Object.hasOwn(credentialModes, operation)) return 'llmInvalidResponse' as const;
  if (isScreening(backend)) {
    if ((operation === 'clear' && backend !== 'presidio_pipeline') || (operation === 'replace' && !replacement?.trim())) return 'llmPresidioReplacementCredential' as const;
    if (operation === 'keep' && (!stored || previous !== backend || binding(backend, stored as Screening) !== binding(backend, fields)))
      return 'llmExternalEndpointCredential' as const;
    const value = { ...optionsFor(backend, fields), backend, direction: fields.direction, mode, timeout_ms,
      action: canRewrite(backend) ? fields.action : 'block' as const,
      ...(!outputOnly && input_messages === 'latest_turn' ? { input_messages } : {}),
      ...(!outputOnly ? { fail_open: fields.fail_open ?? false } : {}),
      ...(fields.direction !== 'input' ? { output_fail_open: fields.output_fail_open ?? false } : {}) };
    if (!validInspector({ ...value, has_credential: operation !== 'clear' })) return 'llmInvalidResponse' as const;
    return { ...value, ...(operation === 'replace' ? { credential: replacement } : {}),
      ...(operation === 'clear' ? { credential: null } : {}) };
  }
  if (moderation && (operation === 'clear' || (operation === 'keep' && previous !== backend)))
    return backend === 'lakera' ? 'llmLakeraRequiresCredential' as const : 'llmModerationRequiresCredential' as const;
  if (operation === 'keep' && previous && (previous !== backend
    || (stored && 'endpoint' in stored && fields.endpoint !== stored.endpoint)))
    return 'llmExternalEndpointCredential' as const;
  if (operation === 'replace' && !replacement?.trim()) return 'llmPresidioReplacementCredential' as const;
  const common = {
    mode, timeout_ms,
    ...(!outputOnly && input_messages === 'latest_turn' ? { input_messages } : {}),
    ...(operation === 'replace' ? { credential: replacement } : {}),
    ...(operation === 'clear' ? { credential: null } : {}),
  };
  if (backend === 'lakera') {
    const base = fields.lakera_base_url === undefined ? '' : fields.lakera_base_url;
    if (base !== '' && !validLakeraBase(base)) return 'llmLakeraBaseInvalid' as const;
    if (operation === 'keep' && base !== storedLakeraBase(stored)) return 'llmExternalEndpointCredential' as const;
    const project = fields.project_id === undefined ? '' : fields.project_id;
    if (project !== '' && !validProject(project)) return 'llmLakeraProjectInvalid' as const;
    if (operation === 'keep' && project !== storedProject(stored)) return 'llmLakeraProjectCredential' as const;
    if (!['input', 'output', 'both'].includes(fields.direction)
      || (fields.output_fail_open !== undefined && typeof fields.output_fail_open !== 'boolean')
      || (fields.fail_open !== undefined && typeof fields.fail_open !== 'boolean')) return 'llmInvalidResponse' as const;
    return { ...common, backend, direction: fields.direction,
      ...(fields.mask_pii === true ? { mask_pii: true, action: 'redact' } : { action: 'block' }),
      ...(project ? { project_id: project } : {}),
      ...(base ? { lakera_base_url: base } : {}),
      ...(!outputOnly ? { fail_open: fields.fail_open ?? false } : {}),
      ...(fields.direction !== 'input' ? { output_fail_open: fields.output_fail_open ?? false } : {}),
    };
  }
  if (backend === 'openai_moderation' && operation === 'keep' && !sameModerationTarget(fields, stored))
    return 'llmExternalEndpointCredential' as const;
  if (advanced) {
    const thresholds = fields.moderation_thresholds ?? [];
    if (!Array.isArray(thresholds) || thresholds.length > 32 || thresholds.some(v => !v || typeof v.category !== 'string')
      || new Set(thresholds.map(v => v.category)).size !== thresholds.length) return 'llmInvalidResponse' as const;
    const settings = { endpoint: fields.moderation_endpoint ?? '', model: fields.moderation_model ?? '',
      category_thresholds: Object.fromEntries(thresholds.map(({category,score}) => [category,score])) };
    const value = { backend: 'openai_moderation' as const, moderation: settings, direction: fields.direction,
      action: 'block' as const, mode, timeout_ms,
      ...(!outputOnly && input_messages === 'latest_turn' ? { input_messages } : {}),
      ...(!outputOnly ? { fail_open: fields.fail_open ?? false } : {}),
      ...(fields.direction !== 'input' ? { output_fail_open: fields.output_fail_open ?? false } : {}) };
    if (!validInspector({ ...value, has_credential: true })) return 'llmInvalidResponse' as const;
    return { ...value, ...(operation === 'replace' ? { credential: replacement } : {}) };
  }
  if (moderation) {
    return { ...common, backend, direction: 'input', action: 'block', fail_open: fields.fail_open ?? false };
  }
  const { endpoint, direction, action, language, entities } = fields;
  return { ...common, endpoint, direction, action, language, entities };
}
