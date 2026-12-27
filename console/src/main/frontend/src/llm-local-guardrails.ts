import type { inputWindows } from './llm-external-guardrails';

export const MAX_LITERAL_LENGTH = 256;
export const guardrailMatchers = { literal: 'llmGuardrailLiteral', regex: 'llmGuardrailRegex', pii: 'llmGuardrailPii' } as const;
export const detectors = {
  email: 'llmPiiEmail', china_mobile: 'llmPiiMobile', china_id_card: 'llmPiiId', bank_card: 'llmPiiCard',
  us_ssn: 'llmPiiSsn', ip_address: 'llmPiiIp', api_key: 'llmPiiKey', jwt: 'llmPiiJwt', private_key: 'llmPiiPrivate',
} as const;

type RuleOptions = {
  direction: 'input' | 'output' | 'both'; action: 'block' | 'redact'; input_messages?: keyof typeof inputWindows;
};
export type GuardrailRule = RuleOptions & (
  { literal: string; case_sensitive?: boolean; join_messages?: boolean; regex?: undefined; pii?: undefined; capture_group?: undefined }
  | { regex: string; capture_group?: 1; literal?: undefined; pii?: undefined; case_sensitive?: undefined; join_messages?: undefined }
  | { pii: keyof typeof detectors; literal?: undefined; regex?: undefined; case_sensitive?: undefined; join_messages?: undefined; capture_group?: undefined }
);
export type GuardrailRuleField = RuleOptions & {
  matcher: keyof typeof guardrailMatchers; pattern?: string; case_sensitive?: boolean; join_messages?: boolean;
  pii?: keyof typeof detectors; firstCapture?: boolean;
};

function validPattern(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && value.length <= MAX_LITERAL_LENGTH;
}

export function validLocalRule(rule: GuardrailRule): boolean {
  if (rule.pii !== undefined) {
    return typeof rule.pii === 'string' && Object.hasOwn(detectors, rule.pii) && rule.literal === undefined
      && rule.regex === undefined && rule.case_sensitive === undefined && rule.join_messages === undefined
      && rule.capture_group === undefined;
  }
  if (rule.regex !== undefined) {
    return validPattern(rule.regex) && rule.literal === undefined && rule.case_sensitive === undefined
      && rule.join_messages === undefined && (rule.capture_group === undefined || rule.capture_group === 1);
  }
  return validPattern(rule.literal) && rule.capture_group === undefined
    && (rule.case_sensitive === undefined || typeof rule.case_sensitive === 'boolean')
    && (rule.join_messages === undefined || typeof rule.join_messages === 'boolean')
    && !(rule.direction === 'output' && rule.join_messages);
}

function options(rule: RuleOptions): RuleOptions {
  const { direction, action, input_messages } = rule;
  return { direction, action, ...(input_messages !== undefined ? { input_messages } : {}) };
}

export function localRuleFields(rule: GuardrailRule): GuardrailRuleField {
  const common = options(rule);
  if (rule.pii !== undefined) return { ...common, matcher: 'pii', pii: rule.pii };
  if (rule.regex !== undefined) return { ...common, matcher: 'regex', pattern: rule.regex, firstCapture: rule.capture_group === 1 };
  return { ...common, matcher: 'literal', pattern: rule.literal, case_sensitive: rule.case_sensitive ?? true,
    join_messages: rule.join_messages ?? false };
}

// Ant Design preserves hidden fields across matcher changes. Only serialize options for the visible matcher.
export function localRulePayload(field: GuardrailRuleField): GuardrailRule {
  const common = options(field);
  if (field.matcher === 'pii') return { ...common, pii: field.pii! };
  if (field.matcher === 'regex') return { ...common, regex: field.pattern!, ...(field.firstCapture ? { capture_group: 1 as const } : {}) };
  return { ...common, literal: field.pattern!, ...(field.case_sensitive === false ? { case_sensitive: false } : {}),
    ...(field.join_messages && field.direction !== 'output' ? { join_messages: true } : {}) };
}
