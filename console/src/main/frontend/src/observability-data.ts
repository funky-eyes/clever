export type Health = { status: string; name: string; protocol: string };
export function readHealth(value: unknown): Health {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid health response');
  const body = value as Record<string, unknown>;
  if (!['status', 'name', 'protocol'].every(key => typeof body[key] === 'string' && !!(body[key] as string).trim())) throw new TypeError('Invalid health response');
  return body as Health;
}

/** Preserve raw exposition, rejecting a 200 HTML/error page instead of labeling it metrics. */
export function readPrometheus(value: unknown): string {
  if (value === null) return ''; // The shared API maps an empty response body to null.
  if (typeof value !== 'string') throw new TypeError('Invalid metrics response');
  const sample = /^[a-zA-Z_:][a-zA-Z0-9_:]*(?:\{(?:[^"\\}]|"(?:\\.|[^"\\])*")*\})?\s+[+-]?(?:(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?|Inf|NaN)(?:\s+\d+)?\s*$/;
  for (const raw of value.split(/\r?\n/)) {
    const line = raw.trim();
    if (line && !line.startsWith('#') && !sample.test(line)) throw new TypeError('Invalid metrics response');
  }
  return value;
}
