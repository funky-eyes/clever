package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** LLM catalog and team grants. Management projections never contain credential material. */
public interface LlmRegistry {
    String PLATFORM = "@platform";

    record Provider(
            String id,
            String teamId,
            String name,
            String baseUrl,
            String adapter,
            boolean enabled,
            boolean hasSecret,
            long version,
            Map<String, String> tags,
            LlmProviderParameters requestParameters) {
        public Provider {
            tags = LlmResourceTags.immutable(tags);
            java.util.Objects.requireNonNull(requestParameters).requireAdapter(adapter);
        }

        public Provider(
                String id,
                String teamId,
                String name,
                String baseUrl,
                String adapter,
                boolean enabled,
                boolean hasSecret,
                long version,
                Map<String, String> tags) {
            this(id, teamId, name, baseUrl, adapter, enabled, hasSecret, version, tags, LlmProviderParameters.NONE);
        }

        public Provider(
                String id,
                String teamId,
                String name,
                String baseUrl,
                String adapter,
                boolean enabled,
                boolean hasSecret,
                long version) {
            this(id, teamId, name, baseUrl, adapter, enabled, hasSecret, version, Map.of());
        }
    }

    enum Capability {
        CHAT("chat"),
        GEMINI_GENERATE("gemini_generate"),
        VIDEO("video"),
        REALTIME("realtime"),
        FUN_ASR("fun_asr"),
        PASSTHROUGH("passthrough"),
        CHAT_AUDIO_INPUT("chat_audio_input"),
        CHAT_AUDIO_OUTPUT("chat_audio_output"),
        EMBEDDINGS("embeddings"),
        RESPONSES("responses"),
        RESPONSES_BRIDGE("responses_bridge"),
        RESPONSES_AUTO("responses_auto"),
        RESPONSES_STATE("responses_state"),
        DECISIONS("decisions"),
        SEMANTIC_CLASSIFIER("semantic_classifier"),
        FILES("files"),
        BATCH("batch"),
        FINE_TUNING("fine_tuning"),
        RERANK("rerank"),
        SPEECH("speech"),
        IMAGE_GENERATION("image_generation"),
        IMAGE_EDITING("image_editing"),
        AUDIO_TRANSCRIPTION("transcription"),
        AUDIO_TRANSLATION("translation"),
        COMPLETIONS("completions");

        private final String wireName;

        Capability(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        boolean usesInferenceTimeouts() {
            return switch (this) {
                case FILES, BATCH, FINE_TUNING, VIDEO, REALTIME, FUN_ASR, PASSTHROUGH -> false;
                default -> true;
            };
        }

        boolean dedicatedEndpoint() {
            return switch (this) {
                case DECISIONS,
                        SEMANTIC_CLASSIFIER,
                        GEMINI_GENERATE,
                        VIDEO,
                        REALTIME,
                        FUN_ASR,
                        PASSTHROUGH,
                        FILES,
                        BATCH,
                        FINE_TUNING,
                        RERANK,
                        SPEECH,
                        IMAGE_GENERATION,
                        IMAGE_EDITING,
                        AUDIO_TRANSCRIPTION,
                        AUDIO_TRANSLATION -> true;
                default -> false;
            };
        }

        public static Capability fromWireName(String value) {
            return switch (value) {
                case "chat" -> CHAT;
                case "gemini_generate" -> GEMINI_GENERATE;
                case "video" -> VIDEO;
                case "realtime" -> REALTIME;
                case "fun_asr" -> FUN_ASR;
                case "passthrough" -> PASSTHROUGH;
                case "chat_audio_input" -> CHAT_AUDIO_INPUT;
                case "chat_audio_output" -> CHAT_AUDIO_OUTPUT;
                case "embeddings" -> EMBEDDINGS;
                case "responses" -> RESPONSES;
                case "responses_bridge" -> RESPONSES_BRIDGE;
                case "responses_auto" -> RESPONSES_AUTO;
                case "responses_state" -> RESPONSES_STATE;
                case "decisions" -> DECISIONS;
                case "semantic_classifier" -> SEMANTIC_CLASSIFIER;
                case "files" -> FILES;
                case "batch" -> BATCH;
                case "fine_tuning" -> FINE_TUNING;
                case "rerank" -> RERANK;
                case "speech" -> SPEECH;
                case "image_generation" -> IMAGE_GENERATION;
                case "image_editing" -> IMAGE_EDITING;
                case "transcription" -> AUDIO_TRANSCRIPTION;
                case "translation" -> AUDIO_TRANSLATION;
                case "completions" -> COMPLETIONS;
                default -> throw new IllegalArgumentException("Invalid model capability");
            };
        }
    }

    record Model(
            String id,
            String teamId,
            String name,
            String providerId,
            String providerModel,
            boolean enabled,
            long version,
            Capability capability,
            String catalogModelId,
            AnthropicPromptCache anthropicPromptCache,
            Map<String, String> selectedProviderTags,
            String selectedAccountId,
            Map<String, String> selectedAccountTags,
            String selectedMemberId,
            LlmModelNetworks networks,
            LlmPassthroughMatch passthroughMatch,
            LlmProviderParameters requestParameters,
            LlmBudgetTags budgetTags) {
        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache,
                Map<String, String> selectedProviderTags,
                String selectedAccountId,
                Map<String, String> selectedAccountTags,
                String selectedMemberId,
                LlmModelNetworks networks,
                LlmPassthroughMatch passthroughMatch,
                LlmProviderParameters requestParameters) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    selectedProviderTags,
                    selectedAccountId,
                    selectedAccountTags,
                    selectedMemberId,
                    networks,
                    passthroughMatch,
                    requestParameters,
                    LlmBudgetTags.EMPTY);
        }

        public Model withBudgetTags(LlmBudgetTags tags) {
            return new Model(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    selectedProviderTags,
                    selectedAccountId,
                    selectedAccountTags,
                    selectedMemberId,
                    networks,
                    passthroughMatch,
                    requestParameters,
                    tags);
        }

        public Model {
            java.util.Objects.requireNonNull(budgetTags);
            java.util.Objects.requireNonNull(networks);
            java.util.Objects.requireNonNull(requestParameters);
            selectedProviderTags = LlmResourceTags.immutable(selectedProviderTags);
            selectedAccountTags = LlmResourceTags.immutable(selectedAccountTags);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache,
                Map<String, String> selectedProviderTags,
                String selectedAccountId,
                Map<String, String> selectedAccountTags,
                String selectedMemberId,
                LlmModelNetworks networks,
                LlmPassthroughMatch passthroughMatch) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    selectedProviderTags,
                    selectedAccountId,
                    selectedAccountTags,
                    selectedMemberId,
                    networks,
                    passthroughMatch,
                    LlmProviderParameters.NONE);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache,
                Map<String, String> selectedProviderTags,
                String selectedAccountId,
                Map<String, String> selectedAccountTags,
                String selectedMemberId) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    selectedProviderTags,
                    selectedAccountId,
                    selectedAccountTags,
                    selectedMemberId,
                    LlmModelNetworks.NONE,
                    null);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache,
                LlmModelNetworks networks) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    Map.of(),
                    null,
                    Map.of(),
                    null,
                    networks,
                    null);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache,
                Map<String, String> selectedProviderTags) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    selectedProviderTags,
                    null,
                    Map.of(),
                    null);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId,
                AnthropicPromptCache anthropicPromptCache) {
            this(
                    id,
                    teamId,
                    name,
                    providerId,
                    providerModel,
                    enabled,
                    version,
                    capability,
                    catalogModelId,
                    anthropicPromptCache,
                    Map.of());
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability,
                String catalogModelId) {
            this(id, teamId, name, providerId, providerModel, enabled, version, capability, catalogModelId, null);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version,
                Capability capability) {
            this(id, teamId, name, providerId, providerModel, enabled, version, capability, null);
        }

        public Model(
                String id,
                String teamId,
                String name,
                String providerId,
                String providerModel,
                boolean enabled,
                long version) {
            this(id, teamId, name, providerId, providerModel, enabled, version, Capability.CHAT);
        }
    }

    static boolean supports(String adapter, Capability capability) {
        if (capability == Capability.RESPONSES_AUTO) return supports(adapter, Capability.RESPONSES_BRIDGE);
        if (capability == Capability.SEMANTIC_CLASSIFIER) return LlmNativeClassifier.adapter(adapter);
        if (LlmNativeClassifier.TYPESAFE.equals(adapter) || SystemOne.OPEN_ROUTER.equals(adapter))
            return capability == Capability.DECISIONS;
        if (capability == Capability.FUN_ASR) return LlmFunAsrWire.supports(adapter);
        if (LlmFunAsrWire.CHINA_ADAPTER.equals(adapter)) return false;
        if (OpenAiRerank.COHERE.equals(adapter) || OpenAiRerank.JINA.equals(adapter))
            return capability == Capability.RERANK;
        if (AzureCohere.ADAPTER.equals(adapter))
            return capability == Capability.RERANK || capability == Capability.EMBEDDINGS;
        if ("bedrock".equals(adapter) && capability == Capability.RERANK) return true;
        boolean videoAdapter = OpenAiVideoWire.ADAPTER.equals(adapter)
                || RunwayVideoWire.ADAPTER.equals(adapter)
                || WanVideoWire.ADAPTER.equals(adapter)
                || SeedanceVideoWire.ADAPTER.equals(adapter);
        if (capability == Capability.VIDEO || videoAdapter) return capability == Capability.VIDEO && videoAdapter;
        if (capability == Capability.REALTIME) return openAiChatWire(adapter);
        if (capability == Capability.PASSTHROUGH) return "openai".equals(adapter);
        if (GoogleGemini.ADAPTER.equals(adapter))
            return capability == Capability.GEMINI_GENERATE || capability == Capability.EMBEDDINGS;
        if (capability == Capability.GEMINI_GENERATE) return "openai".equals(adapter) || "vertex".equals(adapter);
        if (capability == Capability.CHAT_AUDIO_INPUT || capability == Capability.CHAT_AUDIO_OUTPUT)
            return openAiChatWire(adapter);
        if (AzureOpenAi.ADAPTER.equals(adapter)) {
            return switch (capability) {
                case CHAT,
                        RESPONSES,
                        DECISIONS,
                        RESPONSES_BRIDGE,
                        EMBEDDINGS,
                        FILES,
                        BATCH,
                        FINE_TUNING,
                        SPEECH,
                        IMAGE_GENERATION,
                        IMAGE_EDITING,
                        AUDIO_TRANSCRIPTION,
                        AUDIO_TRANSLATION -> true;
                default -> false;
            };
        }
        return "openai".equals(adapter)
                || ("anthropic".equals(adapter)
                        && (capability == Capability.CHAT || capability == Capability.RESPONSES_BRIDGE))
                || (("bedrock".equals(adapter) || "vertex".equals(adapter))
                        && (capability == Capability.CHAT
                                || capability == Capability.EMBEDDINGS
                                || capability == Capability.RESPONSES_BRIDGE));
    }

    static boolean supportsModel(String adapter, Capability capability, String providerModel) {
        if (capability == Capability.RESPONSES_AUTO)
            return supportsModel(adapter, Capability.RESPONSES_BRIDGE, providerModel);
        if (!supports(adapter, capability)) return false;
        if (capability == Capability.SEMANTIC_CLASSIFIER)
            return LlmNativeClassifier.supportsModel(adapter, providerModel);
        if (capability == Capability.PASSTHROUGH) return LlmPassthrough.validOperation(providerModel);
        if (capability == Capability.FUN_ASR) return LlmFunAsrWire.model(providerModel);
        if (capability == Capability.REALTIME)
            return providerModel != null && providerModel.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
        return switch (adapter) {
            case "bedrock" -> BedrockLlm.supportsModel(capability, providerModel);
            case OpenAiVideoWire.ADAPTER -> "cogvideox-3".equals(providerModel);
            case RunwayVideoWire.ADAPTER -> RunwayVideoWire.supportsModel(providerModel);
            case WanVideoWire.ADAPTER -> WanVideoWire.supportsModel(providerModel);
            case SeedanceVideoWire.ADAPTER -> SeedanceVideoWire.supportsModel(providerModel);
            case GoogleGemini.ADAPTER -> GoogleGemini.supportsModel(providerModel);
            case "vertex" ->
                VertexLlm.supportsModel(
                        capability == Capability.GEMINI_GENERATE ? Capability.CHAT : capability, providerModel);
            case AzureOpenAi.ADAPTER, AzureCohere.ADAPTER -> AzureOpenAi.deployment(providerModel);
            default -> true;
        };
    }

    static boolean openAiChatWire(String adapter) {
        return "openai".equals(adapter) || AzureOpenAi.ADAPTER.equals(adapter);
    }

    enum CacheBackend {
        AUTO("auto"),
        MEMORY("memory"),
        SHARED("shared");

        private final String wireName;

        CacheBackend(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static CacheBackend fromWireName(String value) {
            return switch (value) {
                case "memory" -> MEMORY;
                case "auto" -> AUTO;
                case "shared" -> SHARED;
                default -> throw new IllegalArgumentException("Unsupported Chat cache backend");
            };
        }
    }

    /**
     * Chat response cache reuse scope. {@link #CALLER} keeps the historical per-caller isolation; {@link #TEAM}
     * opts into reuse across every caller that shares the owning team, and must remain an explicit choice.
     */
    enum CacheScope {
        CALLER("caller"),
        TEAM("team");

        private final String wireName;

        CacheScope(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static CacheScope fromWireName(String value) {
            return switch (value) {
                case "caller" -> CALLER;
                case "team" -> TEAM;
                default -> throw new IllegalArgumentException("Unsupported Chat cache scope");
            };
        }
    }

    record ChatPolicy(
            long version,
            LlmChatGuardrails.Policy guardrails,
            int cacheTtlSeconds,
            LlmExternalChatInspector.Config externalGuardrails,
            String inspectorCredential,
            LlmSemanticChatCache.Settings semanticCache,
            LlmSemanticRouting.Settings semanticRouting,
            LlmChatEnsemble.Settings ensemble,
            LlmHeadroom.Policy headroom,
            CacheBackend cacheBackend,
            CacheScope cacheScope) {
        public static final int MAX_CACHE_TTL_SECONDS = 604_800;
        public static final ChatPolicy DISABLED = new ChatPolicy(0, null, 0);

        public ChatPolicy(long version, LlmChatGuardrails.Policy guardrails, int cacheTtlSeconds) {
            this(version, guardrails, cacheTtlSeconds, null, null, null, null, null);
        }

        public ChatPolicy(
                long version,
                LlmChatGuardrails.Policy guardrails,
                int cacheTtlSeconds,
                LlmExternalChatInspector.Config externalGuardrails,
                String inspectorCredential,
                LlmSemanticChatCache.Settings semanticCache) {
            this(
                    version,
                    guardrails,
                    cacheTtlSeconds,
                    externalGuardrails,
                    inspectorCredential,
                    semanticCache,
                    null,
                    null);
        }

        public ChatPolicy(
                long version,
                LlmChatGuardrails.Policy guardrails,
                int cacheTtlSeconds,
                LlmExternalChatInspector.Config externalGuardrails,
                String inspectorCredential,
                LlmSemanticChatCache.Settings semanticCache,
                LlmSemanticRouting.Settings semanticRouting,
                LlmChatEnsemble.Settings ensemble) {
            this(
                    version,
                    guardrails,
                    cacheTtlSeconds,
                    externalGuardrails,
                    inspectorCredential,
                    semanticCache,
                    semanticRouting,
                    ensemble,
                    null);
        }

        public ChatPolicy(
                long version,
                LlmChatGuardrails.Policy guardrails,
                int cacheTtlSeconds,
                LlmExternalChatInspector.Config externalGuardrails,
                String inspectorCredential,
                LlmSemanticChatCache.Settings semanticCache,
                LlmSemanticRouting.Settings semanticRouting,
                LlmChatEnsemble.Settings ensemble,
                LlmHeadroom.Policy headroom) {
            this(
                    version,
                    guardrails,
                    cacheTtlSeconds,
                    externalGuardrails,
                    inspectorCredential,
                    semanticCache,
                    semanticRouting,
                    ensemble,
                    headroom,
                    CacheBackend.AUTO);
        }

        public ChatPolicy(
                long version,
                LlmChatGuardrails.Policy guardrails,
                int cacheTtlSeconds,
                LlmExternalChatInspector.Config externalGuardrails,
                String inspectorCredential,
                LlmSemanticChatCache.Settings semanticCache,
                LlmSemanticRouting.Settings semanticRouting,
                LlmChatEnsemble.Settings ensemble,
                LlmHeadroom.Policy headroom,
                CacheBackend cacheBackend) {
            this(
                    version,
                    guardrails,
                    cacheTtlSeconds,
                    externalGuardrails,
                    inspectorCredential,
                    semanticCache,
                    semanticRouting,
                    ensemble,
                    headroom,
                    cacheBackend,
                    CacheScope.CALLER);
        }

        public ChatPolicy {
            java.util.Objects.requireNonNull(cacheBackend);
            java.util.Objects.requireNonNull(cacheScope);
            if (version < 0
                    || cacheTtlSeconds < 0
                    || cacheTtlSeconds > MAX_CACHE_TTL_SECONDS
                    || (cacheTtlSeconds == 0 && semanticCache != null))
                throw new IllegalArgumentException("Invalid Chat policy version or cache TTL");
            if (inspectorCredential != null && externalGuardrails == null)
                throw new IllegalArgumentException("External guardrail configuration is required");
            if (semanticRouting != null && ensemble != null)
                throw new IllegalArgumentException("Select a single Chat routing mode");
            if (headroom != null
                    && headroom.config().cacheRetrieval()
                    && (cacheTtlSeconds == 0
                            || cacheScope != CacheScope.CALLER
                            || semanticCache != null
                            || semanticRouting != null))
                throw new IllegalArgumentException(
                        "Headroom retrieval reuse requires a caller-scoped exact cache and direct routing.");
            if (ensemble != null && headroom != null)
                throw new IllegalArgumentException("Headroom requires direct Chat routing.");
            if (externalGuardrails != null && externalGuardrails.requiresCredential() && inspectorCredential == null)
                throw new IllegalArgumentException("OpenAI Moderation requires a credential");
            if (inspectorCredential != null)
                LlmScreeningClient.validateCredential(externalGuardrails.service(), inspectorCredential);
        }

        @Override
        public String toString() {
            return "ChatPolicy[version=" + version + ", cacheTtlSeconds=" + cacheTtlSeconds + "]";
        }
    }

    default ChatPolicy chatPolicy(String team, String modelId) throws SQLException {
        return ChatPolicy.DISABLED;
    }

    default ChatPolicy replaceChatPolicy(String team, String modelId, ChatPolicy policy) throws SQLException {
        throw new UnsupportedOperationException("Chat policy changes require an LLM registry");
    }

    /** Persist a Chat routing change against the alias version used to validate its registered targets. */
    default ChatPolicy replaceChatPolicy(Model model, ChatPolicy policy) throws SQLException {
        return replaceChatPolicy(model.teamId(), model.id(), policy);
    }

    List<Provider> providers(String team, String after, int limit) throws SQLException;

    boolean hasOwnedProvider(String team) throws SQLException;

    Optional<Provider> provider(String team, String id) throws SQLException;

    void createProvider(Provider provider, String secret) throws SQLException;

    void updateProvider(Provider provider, boolean replaceSecret, String secret) throws SQLException;

    void deleteProvider(String team, String id, long version) throws SQLException;

    List<Model> models(String team, String after, int limit) throws SQLException;

    Optional<Model> model(String team, String id) throws SQLException;

    void createModel(Model model) throws SQLException;

    void updateModel(Model model) throws SQLException;

    void deleteModel(String team, String id, long version) throws SQLException;

    void grantModel(String modelId, String team) throws SQLException;

    void revokeModel(String modelId, String team) throws SQLException;

    List<String> modelTeams(String modelId, String after, int limit) throws SQLException;

    enum RoutingStrategy {
        FAILOVER("failover"),
        ROUND_ROBIN("round_robin"),
        CONSISTENT_HASH("consistent_hash"),
        LEAST_COST("least_cost"),
        LEAST_LATENCY("least_latency"),
        LEAST_BUSY("least_busy");

        private final String wireName;

        RoutingStrategy(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public boolean usesSignals() {
            return this == LEAST_COST || this == LEAST_LATENCY || this == LEAST_BUSY;
        }

        public static RoutingStrategy fromWireName(String value) {
            return switch (value) {
                case "failover" -> FAILOVER;
                case "round_robin" -> ROUND_ROBIN;
                case "consistent_hash" -> CONSISTENT_HASH;
                case "least_cost" -> LEAST_COST;
                case "least_latency" -> LEAST_LATENCY;
                case "least_busy" -> LEAST_BUSY;
                default -> throw new IllegalArgumentException("Invalid LLM routing strategy");
            };
        }
    }

    /** A secret-free selection that can be authorized by stable model ID before dispatch. */
    record Route(
            String teamId,
            String alias,
            String modelId,
            long modelVersion,
            String providerId,
            long providerVersion,
            String baseUrl,
            int priority,
            String adapter,
            RoutingStrategy strategy,
            int weight,
            LlmRetryPolicy retryPolicy,
            LlmHealthStore.Candidate health,
            String providerModel,
            Capability capability,
            int priorityTier,
            LlmRoutingTags routingTags,
            String registrationAlias,
            LlmTargetTimeouts timeouts,
            LlmModelNetworks networks,
            LlmResponsesSurface responsesSurface,
            LlmEffortMapping effortMapping,
            LlmInstructionPolicy instructionPolicy,
            LlmRoutingOptions routingOptions) {
        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability,
                int priorityTier,
                LlmRoutingTags routingTags,
                String registrationAlias,
                LlmTargetTimeouts timeouts,
                LlmModelNetworks networks,
                LlmResponsesSurface responsesSurface,
                LlmEffortMapping effortMapping,
                LlmInstructionPolicy instructionPolicy) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    priorityTier,
                    routingTags,
                    registrationAlias,
                    timeouts,
                    networks,
                    responsesSurface,
                    effortMapping,
                    instructionPolicy,
                    LlmRoutingOptions.DEFAULT);
        }

        public Route {
            java.util.Objects.requireNonNull(routingOptions);
            java.util.Objects.requireNonNull(instructionPolicy);
            java.util.Objects.requireNonNull(effortMapping);
            java.util.Objects.requireNonNull(responsesSurface);
            java.util.Objects.requireNonNull(timeouts);
            java.util.Objects.requireNonNull(networks);
            java.util.Objects.requireNonNull(routingTags);
            java.util.Objects.requireNonNull(strategy);
            java.util.Objects.requireNonNull(retryPolicy);
            requireWeight(weight);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability,
                int priorityTier,
                LlmRoutingTags routingTags,
                String registrationAlias,
                LlmTargetTimeouts timeouts,
                LlmModelNetworks networks,
                LlmResponsesSurface responsesSurface,
                LlmEffortMapping effortMapping) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    priorityTier,
                    routingTags,
                    registrationAlias,
                    timeouts,
                    networks,
                    responsesSurface,
                    effortMapping,
                    LlmInstructionPolicy.LEGACY);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability,
                int priorityTier,
                LlmRoutingTags routingTags,
                String registrationAlias,
                LlmTargetTimeouts timeouts) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    priorityTier,
                    routingTags,
                    registrationAlias,
                    timeouts,
                    LlmModelNetworks.NONE,
                    LlmResponsesSurface.AUTO,
                    LlmEffortMapping.DEFAULT);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability,
                int priorityTier,
                LlmRoutingTags routingTags) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    priorityTier,
                    routingTags,
                    alias,
                    LlmTargetTimeouts.DEFAULT,
                    LlmModelNetworks.NONE,
                    LlmResponsesSurface.AUTO,
                    LlmEffortMapping.DEFAULT);
        }

        public boolean wildcard() {
            return !registrationAlias.equals(alias);
        }

        public Route withHealth(LlmHealthStore.Candidate value) {
            return new Route(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    value,
                    providerModel,
                    capability,
                    priorityTier,
                    routingTags,
                    registrationAlias,
                    timeouts,
                    networks,
                    responsesSurface,
                    effortMapping,
                    instructionPolicy,
                    routingOptions);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability,
                int priorityTier) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    priorityTier,
                    LlmRoutingTags.EMPTY);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel,
                Capability capability) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    capability,
                    0);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health,
                String providerModel) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    providerModel,
                    null);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy,
                LlmHealthStore.Candidate health) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    health,
                    null);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter,
                RoutingStrategy strategy,
                int weight,
                LlmRetryPolicy retryPolicy) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    strategy,
                    weight,
                    retryPolicy,
                    null);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority,
                String adapter) {
            this(
                    teamId,
                    alias,
                    modelId,
                    modelVersion,
                    providerId,
                    providerVersion,
                    baseUrl,
                    priority,
                    adapter,
                    RoutingStrategy.FAILOVER,
                    1,
                    LlmRetryPolicy.DEFAULT);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl,
                int priority) {
            this(teamId, alias, modelId, modelVersion, providerId, providerVersion, baseUrl, priority, null);
        }

        public Route(
                String teamId,
                String alias,
                String modelId,
                long modelVersion,
                String providerId,
                long providerVersion,
                String baseUrl) {
            this(teamId, alias, modelId, modelVersion, providerId, providerVersion, baseUrl, 0);
        }
    }

    int MAX_FALLBACKS = 2;
    int MAX_ROUTING_WEIGHT = 100;

    private static void requireWeight(int weight) {
        if (weight < 1 || weight > MAX_ROUTING_WEIGHT)
            throw new IllegalArgumentException("Routing weight must be between 1 and 100");
    }

    record Target(String providerId, String providerModel, int weight, int priorityTier, LlmModelNetworks networks) {
        public Target {
            requireWeight(weight);
            java.util.Objects.requireNonNull(networks);
        }

        public Target(String providerId, String providerModel, int weight, int priorityTier) {
            this(providerId, providerModel, weight, priorityTier, LlmModelNetworks.NONE);
        }

        public Target(String providerId, String providerModel, int weight) {
            this(providerId, providerModel, weight, 0);
        }

        public Target(String providerId, String providerModel) {
            this(providerId, providerModel, 1);
        }
    }

    record Fallbacks(
            long version,
            List<Target> targets,
            RoutingStrategy strategy,
            int primaryWeight,
            LlmRetryPolicy retryPolicy,
            LlmHealthPolicy healthPolicy,
            int primaryPriorityTier,
            LlmRoutingTags routingTags,
            LlmTargetTimeouts.Policy timeouts,
            LlmResponsesSurface.Policy responsesSurfaces,
            LlmModelNetworks primaryNetworks,
            LlmEffortMapping.Policy effortMappings,
            LlmInstructionPolicy.Policy instructionPolicies,
            LlmRoutingOptions routingOptions) {
        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier,
                LlmRoutingTags routingTags,
                LlmTargetTimeouts.Policy timeouts,
                LlmResponsesSurface.Policy responsesSurfaces,
                LlmModelNetworks primaryNetworks,
                LlmEffortMapping.Policy effortMappings,
                LlmInstructionPolicy.Policy instructionPolicies) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    routingTags,
                    timeouts,
                    responsesSurfaces,
                    primaryNetworks,
                    effortMappings,
                    instructionPolicies,
                    LlmRoutingOptions.DEFAULT);
        }

        public Fallbacks {
            java.util.Objects.requireNonNull(routingOptions);
            java.util.Objects.requireNonNull(instructionPolicies);
            java.util.Objects.requireNonNull(effortMappings);
            java.util.Objects.requireNonNull(responsesSurfaces);
            java.util.Objects.requireNonNull(primaryNetworks);
            java.util.Objects.requireNonNull(timeouts);
            java.util.Objects.requireNonNull(routingTags);
            targets = List.copyOf(targets);
            java.util.Objects.requireNonNull(strategy);
            requireWeight(primaryWeight);
            java.util.Objects.requireNonNull(retryPolicy);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier,
                LlmRoutingTags routingTags,
                LlmTargetTimeouts.Policy timeouts,
                LlmResponsesSurface.Policy responsesSurfaces,
                LlmModelNetworks primaryNetworks,
                LlmEffortMapping.Policy effortMappings) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    routingTags,
                    timeouts,
                    responsesSurfaces,
                    primaryNetworks,
                    effortMappings,
                    LlmInstructionPolicy.Policy.DEFAULT);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier,
                LlmRoutingTags routingTags,
                LlmTargetTimeouts.Policy timeouts,
                LlmResponsesSurface.Policy surfaces) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    routingTags,
                    timeouts,
                    surfaces,
                    LlmModelNetworks.NONE,
                    LlmEffortMapping.Policy.DEFAULT);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier,
                LlmRoutingTags routingTags,
                LlmTargetTimeouts.Policy timeouts) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    routingTags,
                    timeouts,
                    LlmResponsesSurface.Policy.DEFAULT,
                    LlmModelNetworks.NONE,
                    LlmEffortMapping.Policy.DEFAULT);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier,
                LlmRoutingTags routingTags) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    routingTags,
                    LlmTargetTimeouts.Policy.DEFAULT);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy,
                int primaryPriorityTier) {
            this(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retryPolicy,
                    healthPolicy,
                    primaryPriorityTier,
                    LlmRoutingTags.EMPTY);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy,
                LlmHealthPolicy healthPolicy) {
            this(version, targets, strategy, primaryWeight, retryPolicy, healthPolicy, 0);
        }

        public Fallbacks(
                long version,
                List<Target> targets,
                RoutingStrategy strategy,
                int primaryWeight,
                LlmRetryPolicy retryPolicy) {
            this(version, targets, strategy, primaryWeight, retryPolicy, null);
        }

        public Fallbacks(long version, List<Target> targets, RoutingStrategy strategy, int primaryWeight) {
            this(version, targets, strategy, primaryWeight, LlmRetryPolicy.DEFAULT);
        }

        public Fallbacks(long version, List<Target> targets) {
            this(version, targets, RoutingStrategy.FAILOVER, 1);
        }
    }

    Fallbacks fallbacks(String team, String modelId) throws SQLException;

    void replaceFallbacks(String team, String modelId, Fallbacks policy) throws SQLException;

    default List<Route> dueBackgroundHealthTargets(int limit) throws SQLException {
        return List.of();
    }

    default List<LlmHealthStore.Status> targetHealth(String team, String alias, long modelVersion) throws SQLException {
        return List.of();
    }

    default List<LlmHealthStore.Status> targetHealth(
            String team, String alias, long modelVersion, LlmLocalHealthStore local) throws SQLException {
        return targetHealth(team, alias, modelVersion);
    }

    default void replaceFallbacks(String team, String modelId, long version, List<Target> targets) throws SQLException {
        var current = fallbacks(team, modelId);
        replaceFallbacks(
                team,
                modelId,
                new Fallbacks(
                        version,
                        targets,
                        current.strategy(),
                        current.primaryWeight(),
                        current.retryPolicy(),
                        current.healthPolicy(),
                        current.primaryPriorityTier(),
                        current.routingTags(),
                        current.timeouts().retain(targets),
                        current.responsesSurfaces().retain(targets),
                        current.primaryNetworks(),
                        current.effortMappings().retain(targets),
                        current.instructionPolicies().retain(targets),
                        current.routingOptions().retain(targets)));
    }

    Route resolve(String team, String alias) throws SQLException;

    /** Revalidate the selected registration after caller authorization, immediately before each attempt. */
    <T> T dispatchCurrent(Route route, UpstreamTargetPolicy policy, Dispatch<T> dispatch) throws Exception;

    @FunctionalInterface
    interface Dispatch<T> {
        T send(Model model, String adapter, URI baseUrl, String secret) throws Exception;
    }

    final class Conflict extends RuntimeException {
        public Conflict() {
            super("LLM registry resource changed or conflicts with an existing resource");
        }
    }
}
