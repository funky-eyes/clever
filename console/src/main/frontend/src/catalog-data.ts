export type CatalogKind = 'tools' | 'resources' | 'prompts';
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

export type CatalogForm = {
  name: string; description?: string; visibility: string; team_id?: string; enabled: boolean;
  url?: string; request_type?: string; input_schema?: string; headers?: string;
  uri?: string; mime_type?: string; content?: string; template?: string; arguments?: string;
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
    if (fields.headers?.trim()) payload.headers = parseJsonShape(fields.headers, 'object');
  } else if (kind === 'resources') {
    payload.uri = fields.uri;
    payload.mime_type = fields.mime_type || null;
    payload.content = fields.content ?? null;
  } else {
    payload.template = fields.template;
    payload.arguments = parseJsonShape(fields.arguments || '[]', 'array');
  }
  return payload;
}

/** The selected row supplies header derivation only; the MCP server resolves by name. */
export function toolInvocationTarget(entry: CatalogEntry): { name: string; inputSchema: object } | null {
  if (!entry.enabled || !entry.name.trim() || !entry.inputSchema || typeof entry.inputSchema !== 'object' || Array.isArray(entry.inputSchema)) return null;
  return { name: entry.name, inputSchema: entry.inputSchema };
}
