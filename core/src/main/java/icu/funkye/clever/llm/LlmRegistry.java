package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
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
            long version) {}

    enum Capability {
        CHAT("chat"),
        EMBEDDINGS("embeddings"),
        RESPONSES("responses"),
        COMPLETIONS("completions");

        private final String wireName;

        Capability(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Capability fromWireName(String value) {
            return switch (value) {
                case "chat" -> CHAT;
                case "embeddings" -> EMBEDDINGS;
                case "responses" -> RESPONSES;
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
            String catalogModelId) {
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
        return "openai".equals(adapter)
                || ("anthropic".equals(adapter) && capability == Capability.CHAT)
                || (AzureOpenAi.ADAPTER.equals(adapter)
                        && (capability == Capability.CHAT || capability == Capability.EMBEDDINGS));
    }

    static boolean openAiChatWire(String adapter) {
        return "openai".equals(adapter) || AzureOpenAi.ADAPTER.equals(adapter);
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
            String adapter) {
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

    record Target(String providerId, String providerModel) {}

    int MAX_FALLBACKS = 2;

    record Fallbacks(long version, List<Target> targets) {
        public Fallbacks {
            targets = List.copyOf(targets);
        }
    }

    Fallbacks fallbacks(String team, String modelId) throws SQLException;

    void replaceFallbacks(String team, String modelId, long version, List<Target> targets) throws SQLException;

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
