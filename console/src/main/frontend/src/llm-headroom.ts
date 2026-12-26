export type Headroom = {
  api_base: string;
  timeout_ms: number;
  fail_open: boolean;
  ccr_retrieval?: boolean;
  aggregate_usage?: boolean;
  bridge_retrieval?: boolean;
  affinity_header?: boolean;
};

export function validHeadroom(value: unknown): value is Headroom & { has_credential: boolean } {
  if (!value || typeof value !== 'object') return false;
  const policy = value as Record<string, unknown>;
  return typeof policy.api_base === 'string' && !!policy.api_base && policy.api_base.length <= 2048
    && typeof policy.timeout_ms === 'number' && Number.isInteger(policy.timeout_ms)
    && policy.timeout_ms >= 1 && policy.timeout_ms <= 60000
    && typeof policy.fail_open === 'boolean' && typeof policy.has_credential === 'boolean'
    && ['ccr_retrieval', 'aggregate_usage', 'bridge_retrieval', 'affinity_header']
      .every(key => policy[key] === undefined || typeof policy[key] === 'boolean');
}

export function headroomFields(policy?: Headroom | null): Required<Headroom> {
  return {
    api_base: policy?.api_base ?? '',
    timeout_ms: policy?.timeout_ms ?? 60000,
    fail_open: policy?.fail_open ?? false,
    ccr_retrieval: policy?.ccr_retrieval ?? false,
    aggregate_usage: policy?.aggregate_usage ?? false,
    bridge_retrieval: policy?.bridge_retrieval ?? false,
    affinity_header: policy?.affinity_header ?? false,
  };
}

export function headroomPayload(policy: Headroom, statefulResponses: boolean, bridgeResponses: boolean): Headroom {
  const { api_base, timeout_ms, fail_open } = policy;
  const retrieval = !statefulResponses && policy.ccr_retrieval === true;
  return {
    api_base, timeout_ms, fail_open, ccr_retrieval: retrieval,
    ...(retrieval && policy.aggregate_usage ? { aggregate_usage: true } : {}),
    ...(retrieval && bridgeResponses && policy.bridge_retrieval ? { bridge_retrieval: true } : {}),
    ...(retrieval && policy.affinity_header ? { affinity_header: true } : {}),
  };
}
