import type { MessageKey } from './i18n';
import type { ModelCapability, ProviderAdapter } from './llm-data';

export const adapterLabels = {
  openai: 'llmAdapterOpenAi',
  anthropic: 'llmAdapterAnthropic',
  'azure-openai': 'llmAdapterAzure',
  bedrock: 'llmAdapterBedrock',
  vertex: 'llmAdapterVertex',
  zhipuai: 'llmAdapterZhipuAi',
  runwayml: 'llmAdapterRunway',
  cohere: 'llmAdapterCohere',
  jina: 'llmAdapterJina',
} as const satisfies Record<ProviderAdapter, MessageKey>;

export const adapterEndpointHelp: Partial<Record<ProviderAdapter, MessageKey>> = {
  'azure-openai': 'llmAzureEndpointHelp',
  bedrock: 'llmBedrockEndpointHelp',
  vertex: 'llmVertexEndpointHelp',
  zhipuai: 'llmZhipuAiEndpointHelp',
  runwayml: 'llmRunwayEndpointHelp',
  cohere: 'llmCohereEndpointHelp',
  jina: 'llmJinaEndpointHelp',
};

export const adapterCredentialHelp: Partial<Record<ProviderAdapter, MessageKey>> = {
  'azure-openai': 'llmAzureCredentialHelp',
  bedrock: 'llmBedrockCredentialHelp',
  vertex: 'llmVertexCredentialHelp',
};

export function upstreamModelHelp(adapter: ProviderAdapter | undefined, capability: ModelCapability): MessageKey | undefined {
  if (capability === 'passthrough') return 'llmPassthroughOperationHelp';
  if (adapter === 'bedrock') return capability === 'embeddings' ? 'llmBedrockEmbeddingsHelp' : 'llmBedrockChatHelp';
  if (adapter === 'vertex') return capability === 'embeddings' ? 'llmVertexEmbeddingsHelp' : 'llmVertexChatHelp';
}
