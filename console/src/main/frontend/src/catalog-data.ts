export type CatalogKind = 'tools' | 'resources' | 'prompts';
export type CatalogPromptArgument = {
  name: string; title?: string; description?: string; required?: boolean; [key: string]: unknown;
};
export type CatalogEntry = {
  id: string; name: string; gateway_id: string | null; enabled: boolean;
  visibility: string; version?: number; uri?: string; description?: string;
  [key: string]: unknown;
};

/** List responses are unpaginated arrays unless pagination is explicitly requested. */
export function readCatalog(value: unknown): CatalogEntry[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid catalog response');
  return value.map((item: unknown) => {
    if (!item || typeof item !== 'object' || Array.isArray(item)) throw new TypeError('Invalid catalog entry');
    const entry = item as Record<string, unknown>;
    if (typeof entry.id !== 'string' || !entry.id ||
        !(typeof entry.name === 'string' || (entry.name == null && typeof entry.uri === 'string')) ||
        typeof entry.enabled !== 'boolean' || typeof entry.visibility !== 'string' ||
        !(entry.gateway_id === null || typeof entry.gateway_id === 'string')) throw new TypeError('Invalid catalog entry');
    if (entry.gateway_id === null && (typeof entry.version !== 'number' || !Number.isInteger(entry.version))) {
      throw new TypeError('Missing local catalog version');
    }
    return { ...entry, name: entry.name ?? entry.uri } as CatalogEntry;
  });
}

export function parseJsonShape(input: string, shape: 'object' | 'array'): object {
  const parsed: unknown = JSON.parse(input);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed) !== (shape === 'array')) {
    throw new TypeError(`Expected JSON ${shape}`);
  }
  return parsed;
}

export function readPromptArguments(value: unknown): CatalogPromptArgument[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid prompt arguments');
  return value.map(argument => {
    if (!argument || typeof argument !== 'object' || Array.isArray(argument)) throw new TypeError('Invalid prompt arguments');
    const item = argument as Record<string, unknown>;
    if (typeof item.name !== 'string'
      || (item.title !== undefined && typeof item.title !== 'string')
      || (item.description !== undefined && typeof item.description !== 'string')
      || (item.required !== undefined && typeof item.required !== 'boolean')) throw new TypeError('Invalid prompt arguments');
    return { ...item, name: item.name } as CatalogPromptArgument;
  });
}

export type CatalogForm = {
  name: string; description?: string; visibility: string; team_id?: string; enabled: boolean;
  url?: string; request_type?: string; input_schema?: string; headers?: string;
  header_entries?: Array<{ name: string; value: string; original_name?: string }>;
  header_removals?: string[]; replace_headers?: boolean;
  uri?: string; mime_type?: string; content?: string; template?: string;
  prompt_arguments?: CatalogPromptArgument[];
  arguments?: string;
};

/** Only send edited fields and never round-trip the server's masked Tool headers. */
export function catalogPayload(kind: CatalogKind, fields: CatalogForm, version?: number): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    name: fields.name, description: fields.description || null,
    visibility: fields.visibility, enabled: fields.enabled,
  };
  // An omitted field on update preserves the old scope; clear a previous team explicitly.
  if (fields.visibility === 'team') payload.team_id = fields.team_id;
  else if (version !== undefined) payload.team_id = null;
  if (version !== undefined) payload.version = version;
  if (kind === 'tools') {
    payload.url = fields.url;
    payload.request_type = fields.request_type;
    payload.input_schema = parseJsonShape(fields.input_schema || '{}', 'object');
    const headerEntries = fields.header_entries ?? [];
    const activeEntries = headerEntries.filter(entry => entry?.name?.trim());
    if (version !== undefined && (fields.replace_headers === true || activeEntries.length > 0 || (fields.header_removals?.length ?? 0) > 0)) {
      const patch: Record<string, string> = {};
      const removals = new Map((fields.header_removals ?? []).map(name => [name.toLowerCase(), name]));
      const seen = new Set<string>();
      for (const entry of activeEntries) {
        const name = entry.name.trim();
        const value = typeof entry.value === 'string' ? entry.value : '';
        const originalName = typeof entry.original_name === 'string' ? entry.original_name : '';
        const normalizedName = name.toLowerCase();
        if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name) || /[\r\n]/.test(value) || seen.has(normalizedName)) {
          throw new TypeError('invalid_headers');
        }
        seen.add(normalizedName);
        if (originalName && name.toLowerCase() === originalName.toLowerCase() && value === '') continue;
        if (!value) throw new TypeError('invalid_headers');
        if (originalName && name.toLowerCase() !== originalName.toLowerCase()) removals.set(originalName.toLowerCase(), originalName);
        Object.defineProperty(patch, name, { value, enumerable: true, configurable: true, writable: true });
      }
      if (Object.keys(patch).length > 0) payload.headers_patch = patch;
      if (removals.size > 0) payload.headers_remove = [...removals.values()];
    } else if (fields.replace_headers === true || activeEntries.length > 0) {
      const headers: Record<string, string> = {};
      const seen = new Set<string>();
      for (const entry of activeEntries) {
        const name = entry.name.trim();
        const value = typeof entry.value === 'string' ? entry.value : '';
        const normalizedName = name.toLowerCase();
        if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name) || /[\r\n]/.test(value) || !value || seen.has(normalizedName)) {
          throw new TypeError('invalid_headers');
        }
        seen.add(normalizedName);
        Object.defineProperty(headers, name, { value, enumerable: true, configurable: true, writable: true });
      }
      payload.headers = headers;
    } else if (fields.headers?.trim()) payload.headers = parseJsonShape(fields.headers, 'object');
  } else if (kind === 'resources') {
    payload.uri = fields.uri;
    payload.mime_type = fields.mime_type || null;
    payload.content = fields.content ?? null;
  } else {
    payload.template = fields.template;
    if (fields.prompt_arguments) {
      const names = new Set<string>();
      payload.arguments = fields.prompt_arguments.map(argument => {
        const name = typeof argument?.name === 'string' ? argument.name.trim() : '';
        const normalizedName = name.toLowerCase();
        if (!name || names.has(normalizedName)
          || (argument.title !== undefined && typeof argument.title !== 'string')
          || (argument.description !== undefined && typeof argument.description !== 'string')
          || (argument.required !== undefined && typeof argument.required !== 'boolean')) {
          throw new TypeError('invalid_prompt_arguments');
        }
        names.add(normalizedName);
        const extensions = Object.fromEntries(Object.entries(argument).filter(([key]) => !['name', 'title', 'description', 'required'].includes(key)));
        return {
          ...extensions,
          name,
          ...(argument.title?.trim() ? { title: argument.title.trim() } : {}),
          ...(argument.description?.trim() ? { description: argument.description.trim() } : {}),
          ...(argument.required !== undefined ? { required: argument.required } : {}),
        };
      });
    } else payload.arguments = parseJsonShape(fields.arguments || '[]', 'array');
  }
  return payload;
}

/** The selected row supplies header derivation only; the MCP server resolves by name. */
export function toolInvocationTarget(entry: CatalogEntry): { name: string; inputSchema: object } | null {
  if (!entry.enabled || !entry.name.trim() || !entry.inputSchema || typeof entry.inputSchema !== 'object' || Array.isArray(entry.inputSchema)) return null;
  return { name: entry.name, inputSchema: entry.inputSchema };
}
