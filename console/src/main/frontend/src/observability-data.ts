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

export type RuntimeSample = {
  at: number; processStart: number | null; heapUsed: number | null; heapMax: number | null;
  jdbcActive: number | null; jdbcPending: number | null; mcpTotal: number | null; mcpErrors: number | null;
  mcpSeries: Readonly<Record<string, number>> | null;
};
export type RuntimePoint = RuntimeSample & { mcpRate: number | null; mcpErrorRate: number | null };

/** Scale horizontal positions by sample time; missing values break the line. */
export function trendSegments(points: { at: number; value: number | null }[]): string[] {
  if (points.length < 2 || points.some((point, i) => !Number.isFinite(point.at) || (i > 0 && point.at <= points[i - 1].at))) return [];
  const values = points.map(p => p.value).filter((v): v is number => v !== null && Number.isFinite(v));
  if (values.length < 2) return [];
  const max = Math.max(...values, 0.000001);
  const start = points[0].at, duration = points.at(-1)!.at - start;
  const segments: string[] = []; let segment: string[] = [];
  for (const point of points) {
    if (point.value === null || !Number.isFinite(point.value)) {
      if (segment.length > 1) segments.push(segment.join(' '));
      segment = [];
    } else {
      segment.push(`${((point.at - start) / duration * 200).toFixed(2)},${(46 - point.value / max * 42).toFixed(2)}`);
    }
  }
  if (segment.length > 1) segments.push(segment.join(' '));
  return segments;
}

/** Requests are bounded even if an API implementation ignores AbortSignal. */
export function createDashboardScope(api: (path: string, init?: RequestInit) => Promise<unknown>, timeoutMs = 10000) {
  let active = true;
  const pending = new Set<{ controller: AbortController; cancel: () => void }>();
  const assertActive = () => { if (!active) throw new DOMException('Aborted', 'AbortError'); };
  return {
    isActive: () => active,
    ensureActive: assertActive,
    async request(path: string): Promise<unknown> {
      assertActive();
      const controller = new AbortController();
      let rejectRequest!: (reason: unknown) => void;
      const deadline = new Promise<never>((_, reject) => { rejectRequest = reject; });
      const entry = { controller, cancel: () => rejectRequest(new DOMException('Aborted', 'AbortError')) };
      pending.add(entry);
      const timer = setTimeout(() => { rejectRequest(new DOMException('Timed out', 'TimeoutError')); controller.abort(); }, timeoutMs);
      try {
        const result = await Promise.race([Promise.resolve().then(() => { assertActive(); return api(path, { signal: controller.signal }); }), deadline]);
        assertActive();
        return result;
      } catch (error) { assertActive(); throw error; }
      finally { clearTimeout(timer); pending.delete(entry); }
    },
    dispose() {
      active = false;
      for (const entry of pending) { entry.controller.abort(); entry.cancel(); }
      pending.clear();
    },
  };
}
export type DashboardScope = ReturnType<typeof createDashboardScope>;

/** A bounded selection of process-local exposition values; absence is never converted to zero. */
export function parseRuntimeSample(raw: string, at: number): RuntimeSample {
  const gauges = new Map<string, number>();
  const series: Record<string, number> = Object.create(null);
  let total = 0, errors = 0, seen = false, invalidSeries = false;
  for (const line of raw.split(/\r?\n/)) {
    const match = /^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{(.*)\})?\s+([+-]?(?:(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?|Inf|NaN))(?:\s+\d+)?\s*$/.exec(line.trim());
    if (!match) continue;
    const [, name, labels, rawValue] = match;
    const value = Number(rawValue);
    if (!Number.isFinite(value) || value < 0) { if (name === 'clever_mcp_requests_total') invalidSeries = true; continue; }
    if (!labels) gauges.set(name, value);
    if (name === 'clever_mcp_requests_total' && labels) {
      const outcome = /(?:^|,)outcome="([^"]+)"(?:,|$)/.exec(labels)?.[1];
      if (!outcome || Object.hasOwn(series, labels)) { invalidSeries = true; continue; }
      series[labels] = value;
      seen = true; total += value;
      if (outcome === 'client_error' || outcome === 'upstream_error' || outcome === 'internal_error' || outcome === 'rejected') errors += value;
    }
  }
  const get = (name: string) => gauges.get(name) ?? null;
  return { at, processStart: get('clever_process_start_time_seconds'), heapUsed: get('clever_jvm_memory_used_bytes'),
    heapMax: get('clever_jvm_memory_max_bytes'), jdbcActive: get('clever_jdbc_pool_active_connections'),
    jdbcPending: get('clever_jdbc_pool_pending_threads'), mcpTotal: seen && !invalidSeries ? total : null, mcpErrors: seen && !invalidSeries ? errors : null,
    mcpSeries: seen && !invalidSeries ? series : null };
}

/** The start-time guard is best effort: it cannot prove a load balancer stayed on one replica. */
export function appendRuntimeSample(history: RuntimePoint[], sample: RuntimeSample, limit = 30): RuntimePoint[] {
  const previous = history.at(-1);
  const sameProcess = !!previous && sample.processStart !== null && sample.processStart === previous.processStart;
  const elapsed = previous ? (sample.at - previous.at) / 1000 : 0;
  const total = sameProcess && previous.mcpTotal !== null && sample.mcpTotal !== null ? sample.mcpTotal - previous.mcpTotal : -1;
  const errors = sameProcess && previous.mcpErrors !== null && sample.mcpErrors !== null ? sample.mcpErrors - previous.mcpErrors : -1;
  const seriesStable = previous?.mcpSeries && sample.mcpSeries
    && Object.keys(previous.mcpSeries).length === Object.keys(sample.mcpSeries).length
    && Object.entries(previous.mcpSeries).every(([key, value]) => Object.hasOwn(sample.mcpSeries!, key) && sample.mcpSeries![key] >= value);
  const valid = !!seriesStable && elapsed > 0 && total >= 0 && errors >= 0 && errors <= total;
  const point: RuntimePoint = { ...sample, mcpRate: valid ? total / elapsed : null,
    mcpErrorRate: valid && total > 0 ? 100 * errors / total : null };
  return [...(sameProcess ? history : []), point].slice(-Math.max(1, limit));
}
