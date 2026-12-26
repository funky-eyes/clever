import type { MessageKey } from './i18n';
import type { ModelCapability, ProviderAdapter } from './llm-data';

export const adapterLabels = {
  openai: 'llmAdapterOpenAi',
  anthropic: 'llmAdapterAnthropic',
  'azure-openai': 'llmAdapterAzure',
  'azure-cohere': 'llmAdapterAzureCohere',
  bedrock: 'llmAdapterBedrock',
  vertex: 'llmAdapterVertex',
  google: 'llmAdapterGoogle',
  typesafe: 'llmAdapterTypeSafe',
  openrouter: 'llmAdapterOpenRouter',
  zhipuai: 'llmAdapterZhipuAi',
  runwayml: 'llmAdapterRunway',
  alibaba: 'llmAdapterAlibaba',
  'alibaba-cn': 'llmAdapterAlibabaChina',
  volcengine: 'llmAdapterVolcengine',
  cohere: 'llmAdapterCohere',
  jina: 'llmAdapterJina',
} as const satisfies Record<ProviderAdapter, MessageKey>;

export const adapterEndpointHelp: Partial<Record<ProviderAdapter, MessageKey>> = {
  'azure-openai': 'llmAzureEndpointHelp',
  'azure-cohere': 'llmAzureCohereEndpointHelp',
  bedrock: 'llmBedrockEndpointHelp',
  vertex: 'llmVertexEndpointHelp',
  google: 'llmGoogleEndpointHelp',
  typesafe: 'llmTypeSafeEndpointHelp',
  openrouter: 'llmOpenRouterEndpointHelp',
  zhipuai: 'llmZhipuAiEndpointHelp',
  runwayml: 'llmRunwayEndpointHelp',
  alibaba: 'llmAlibabaEndpointHelp',
  'alibaba-cn': 'llmAlibabaEndpointHelp',
  volcengine: 'llmVolcengineEndpointHelp',
  cohere: 'llmCohereEndpointHelp',
  jina: 'llmJinaEndpointHelp',
};

export const adapterCredentialHelp: Partial<Record<ProviderAdapter, MessageKey>> = {
  'azure-openai': 'llmAzureCredentialHelp',
  'azure-cohere': 'llmAzureCredentialHelp',
  bedrock: 'llmBedrockCredentialHelp',
  vertex: 'llmVertexCredentialHelp',
  google: 'llmGoogleCredentialHelp',
};

export function upstreamModelHelp(adapter: ProviderAdapter | undefined, capability: ModelCapability): MessageKey | undefined {
  if (capability === 'semantic_classifier') return adapter === 'typesafe' ? 'llmJevModelHelp' : 'llmGeminiDecisionModelHelp';
  if (capability === 'decisions' && adapter && adapter !== 'openai') return 'llmSystemOneModelHelp';
  if (capability === 'passthrough') return 'llmPassthroughOperationHelp';
  if (adapter === 'azure-cohere') return 'llmAzureCohereModelHelp';
  if (adapter === 'bedrock') {
    if (capability === 'embeddings') return 'llmBedrockEmbeddingsHelp';
    if (capability === 'rerank') return 'llmBedrockRerankHelp';
    return 'llmBedrockChatHelp';
  }
  if (adapter === 'google') return 'llmGoogleModelHelp';
  if (adapter === 'vertex') return capability === 'embeddings' ? 'llmVertexEmbeddingsHelp' : 'llmVertexChatHelp';
}
