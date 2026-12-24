export const inspectionServices = { presidio: 'llmPresidioBackend', openai_moderation: 'llmModerationBackend', lakera: 'llmLakeraBackend' } as const;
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
type Moderation = {
  backend: 'openai_moderation' | 'lakera';
  direction: Presidio['direction'];
  project_id?: string;
  output_fail_open?: boolean;
  action: 'block';
  fail_open?: boolean;
};

export type InspectorView = Common & { has_credential: boolean } & (Presidio | Moderation);
export type InspectorFields = Required<Common> & Presidio & { backend: InspectionService; project_id: string; fail_open: boolean; output_fail_open: boolean };

export function validEntities(entities: unknown[]): boolean {
  return entities.length >= 1 && entities.length <= 32 && new Set(entities).size === entities.length
    && entities.every((entity) => typeof entity === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(entity));
}

export function validInspector(value: InspectorView): boolean {
  if (typeof value !== 'object' || !value || !['monitor', 'enforce'].includes(value.mode)
    || !Number.isInteger(value.timeout_ms) || value.timeout_ms < 50 || value.timeout_ms > 2000
    || typeof value.has_credential !== 'boolean' || 'credential' in value
    || (value.input_messages !== undefined
      && (typeof value.input_messages !== 'string' || !Object.hasOwn(inputWindows, value.input_messages)))) return false;
  if ('project_id' in value && (!('backend' in value) || value.backend !== 'lakera' || !validProject(value.project_id))) return false;
  if ('backend' in value) {
    if (value.action !== 'block' || !value.has_credential
      || (value.fail_open !== undefined && typeof value.fail_open !== 'boolean')
      || 'endpoint' in value || 'model' in value || 'language' in value || 'entities' in value) return false;
    if (value.backend === 'openai_moderation') return value.direction === 'input' && !('output_fail_open' in value);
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
    backend: 'presidio', project_id: '', fail_open: false, output_fail_open: false, input_messages: value?.input_messages ?? 'all',
    mode: value?.mode ?? 'monitor', timeout_ms: value?.timeout_ms ?? 500,
    endpoint: '', direction: 'input', action: 'redact', language: 'en', entities: [],
  };
  if (!value) return defaults;
  if ('backend' in value) return {
    ...defaults, backend: value.backend, direction: value.direction, project_id: storedProject(value),
    fail_open: value.fail_open ?? false, output_fail_open: value.output_fail_open ?? false,
  };
  const { endpoint, direction, action, language, entities } = value;
  return { ...defaults, endpoint, direction, action, language, entities };
}

export function storedService(stored?: InspectorView): InspectionService | undefined {
  if (!stored?.has_credential) return undefined;
  return 'backend' in stored ? stored.backend : 'presidio';
}

export function storedProject(view?: InspectorView) {
  return view && 'backend' in view && view.backend === 'lakera' ? view.project_id ?? '' : '';
}

// Uncommitted plaintext belongs only to the service for which the operator entered it.
export function changeInspector(backend: InspectionService, stored?: InspectorView) {
  const previous = storedService(stored);
  const mode = previous === backend ? 'keep' : backend === 'presidio' ? 'clear' : 'replace';
  return { inspectorCredential: undefined, inspectorCredentialMode: mode, external: {
    backend, project_id: backend === 'lakera' ? storedProject(stored) : '', direction: 'input', fail_open: false, output_fail_open: false,
  } } as const;
}

export function inspectorPayload(fields: InspectorFields, stored: InspectorView | undefined,
  operation: keyof typeof credentialModes, replacement?: string) {
  const { backend, mode, timeout_ms, input_messages } = fields;
  const moderation = backend !== 'presidio';
  const previous = storedService(stored);
  const outputOnly = backend === 'lakera' && fields.direction === 'output';
  if ((!outputOnly && !['all', 'latest_turn'].includes(input_messages)) || !Object.hasOwn(inspectionServices, backend)
    || !Object.hasOwn(credentialModes, operation)) return 'llmInvalidResponse' as const;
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
    const project = fields.project_id === undefined ? '' : fields.project_id;
    if (project !== '' && !validProject(project)) return 'llmLakeraProjectInvalid' as const;
    if (operation === 'keep' && project !== storedProject(stored)) return 'llmLakeraProjectCredential' as const;
    if (!['input', 'output', 'both'].includes(fields.direction)
      || (fields.output_fail_open !== undefined && typeof fields.output_fail_open !== 'boolean')
      || (fields.fail_open !== undefined && typeof fields.fail_open !== 'boolean')) return 'llmInvalidResponse' as const;
    return { ...common, backend, direction: fields.direction, action: 'block',
      ...(project ? { project_id: project } : {}),
      ...(!outputOnly ? { fail_open: fields.fail_open ?? false } : {}),
      ...(fields.direction !== 'input' ? { output_fail_open: fields.output_fail_open ?? false } : {}),
    };
  }
  if (moderation) {
    return { ...common, backend, direction: 'input', action: 'block', fail_open: fields.fail_open ?? false };
  }
  const { endpoint, direction, action, language, entities } = fields;
  return { ...common, endpoint, direction, action, language, entities };
}
