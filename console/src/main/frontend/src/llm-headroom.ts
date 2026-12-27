export type Headroom = {
  api_base: string;
  timeout_ms: number;
  fail_open: boolean;
  ccr_retrieval?: boolean;
  aggregate_usage?: boolean;
  estimate_missing_usage?: boolean;
  cache_retrieval?: boolean;
  bridge_retrieval?: boolean;
  affinity_header?: boolean;
  turn_id_utf8?: boolean;
};

export function validHeadroom(value: unknown): value is Headroom & { has_credential: boolean } {
  if (!value || typeof value !== 'object') return false;
  const policy = value as Record<string, unknown>;
  return typeof policy.api_base === 'string' && !!policy.api_base && policy.api_base.length <= 2048
    && typeof policy.timeout_ms === 'number' && Number.isInteger(policy.timeout_ms)
    && policy.timeout_ms >= 1 && policy.timeout_ms <= 60000
    && typeof policy.fail_open === 'boolean' && typeof policy.has_credential === 'boolean'
    && (!(policy.estimate_missing_usage || policy.cache_retrieval)
      || (policy.ccr_retrieval === true && policy.aggregate_usage === true))
    && ['ccr_retrieval', 'aggregate_usage', 'estimate_missing_usage', 'cache_retrieval', 'bridge_retrieval', 'affinity_header', 'turn_id_utf8']
      .every(key => policy[key] === undefined || typeof policy[key] === 'boolean');
}

export function headroomFields(policy?: Headroom | null): Headroom {
  return {
    api_base: policy?.api_base ?? '',
    timeout_ms: policy?.timeout_ms ?? 60000,
    fail_open: policy?.fail_open ?? false,
    ccr_retrieval: policy?.ccr_retrieval ?? false,
    aggregate_usage: policy?.aggregate_usage ?? false,
    ...(policy?.estimate_missing_usage ? { estimate_missing_usage: true } : {}),
    ...(policy?.cache_retrieval ? { cache_retrieval: true } : {}),
    bridge_retrieval: policy?.bridge_retrieval ?? false,
    affinity_header: policy?.affinity_header ?? false,
    ...(policy?.turn_id_utf8 ? { turn_id_utf8: true } : {}),
  };
}

export function headroomPayload(policy: Headroom, statefulResponses: boolean, bridgeResponses: boolean, exactCache = false): Headroom {
  const { api_base, timeout_ms, fail_open } = policy;
  const retrieval = !statefulResponses && policy.ccr_retrieval === true;
  return {
    api_base, timeout_ms, fail_open, ccr_retrieval: retrieval,
    ...(policy.turn_id_utf8 ? { turn_id_utf8: true } : {}),
    ...(retrieval && policy.aggregate_usage ? { aggregate_usage: true } : {}),
    ...(retrieval && policy.aggregate_usage && policy.estimate_missing_usage ? { estimate_missing_usage: true } : {}),
    ...(retrieval && policy.aggregate_usage && exactCache && policy.cache_retrieval ? { cache_retrieval: true } : {}),
    ...(retrieval && bridgeResponses && policy.bridge_retrieval ? { bridge_retrieval: true } : {}),
    ...(retrieval && policy.affinity_header ? { affinity_header: true } : {}),
  };
}
