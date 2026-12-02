import type { Model, Provider } from './llm-data';

export type LlmClient = 'claude-code' | 'codex';

export function clientForAlias(model: Model, provider?: Provider): LlmClient | undefined {
  if (model.team_id === null || !model.enabled) return undefined;
  if (model.capability === 'chat' && provider?.adapter === 'anthropic' && provider.enabled) return 'claude-code';
  if (['responses', 'responses_bridge', 'responses_state'].includes(model.capability)) return 'codex';
  return undefined;
}

function shellQuote(value: string) {
  return "'" + value.replaceAll("'", "'\"'\"'") + "'";
}

export function clientSetupCommand(client: LlmClient, origin: string, alias: string, tokenPrompt: string) {
  const prompt = [
    '(',
    `  printf '%s ' ${shellQuote(tokenPrompt)}`,
    '  IFS= read -rs CLEVER_LLM_TOKEN || exit',
    "  printf '\\n'",
    '  [ -n "$CLEVER_LLM_TOKEN" ] || exit 1',
  ];
  if (client === 'claude-code') {
    return [...prompt,
      '  unset ANTHROPIC_API_KEY ANTHROPIC_CUSTOM_HEADERS',
      `  export ANTHROPIC_BASE_URL=${shellQuote(origin)}`,
      '  export ANTHROPIC_AUTH_TOKEN="$CLEVER_LLM_TOKEN"',
      '  unset CLEVER_LLM_TOKEN',
      `  export ANTHROPIC_MODEL=${shellQuote(alias)}`,
      '  export ANTHROPIC_CUSTOM_MODEL_OPTION="$ANTHROPIC_MODEL"',
      '  export ANTHROPIC_DEFAULT_SONNET_MODEL="$ANTHROPIC_MODEL"',
      '  export ANTHROPIC_DEFAULT_OPUS_MODEL="$ANTHROPIC_MODEL"',
      '  export ANTHROPIC_DEFAULT_HAIKU_MODEL="$ANTHROPIC_MODEL"',
      '  export CLAUDE_CODE_SUBAGENT_MODEL="$ANTHROPIC_MODEL"',
      '  claude',
      ')',
    ].join('\n');
  }
  const provider = 'model_providers.clever';
  const settings = [
    `model=${JSON.stringify(alias)}`,
    'model_provider="clever"',
    'model_reasoning_effort="none"',
    'model_reasoning_summary="none"',
    'web_search="disabled"',
    'features.multi_agent=false',
    'features.apps=false',
    'features.skill_search=false',
    `${provider}.name="Clever"`,
    `${provider}.base_url=${JSON.stringify(`${origin}/v1`)}`,
    `${provider}.env_key="CLEVER_LLM_TOKEN"`,
    `${provider}.wire_api="responses"`,
    `${provider}.requires_openai_auth=false`,
    `${provider}.supports_websockets=false`,
  ];
  return [...prompt, '  export CLEVER_LLM_TOKEN',
    ['  codex', ...settings.map((setting) => `    -c ${shellQuote(setting)}`)].join(' \\\n'), ')',
  ].join('\n');
}
