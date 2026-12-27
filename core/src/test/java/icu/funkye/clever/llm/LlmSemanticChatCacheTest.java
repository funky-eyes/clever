package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmExactChatCache.Key;
import icu.funkye.clever.llm.LlmRegistry.Capability;
import icu.funkye.clever.llm.LlmRegistry.Route;
import icu.funkye.clever.llm.LlmSemanticChatCache.Query;
import icu.funkye.clever.llm.LlmSemanticChatCache.Settings;
import icu.funkye.clever.llm.LlmSemanticChatCache.Vector;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.llm.LlmSemanticChatCache.eligibleText;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmSemanticChatCacheTest {
    @Test
    void malformedStopSequencesBypassSemanticLookupBeforeEmbedding() {
        var body = request("question");
        body.put("stop", "\ud800");
        assertThat(eligibleText(body)).isNull();
        body.putArray("stop").add("end").add("\udc00");
        assertThat(eligibleText(body, true)).isNull();
        body.putArray("stop").add("終").add("😃");
        assertThat(eligibleText(body)).isEqualTo("question");
    }

    @Test
    void optsIntoSemanticTextBlocksWithoutAcceptingOtherContent() {
        var body = request("original");
        var message = (ObjectNode) body.path("messages").get(0);
        var parts = message.putArray("content");
        parts.addObject().put("type", "text").put("text", "hello ");
        parts.addObject().put("type", "text").put("text", "world");
        assertThat(eligibleText(body)).isNull();
        assertThat(eligibleText(body, true)).isEqualTo("hello world");

        var history = body.deepCopy();
        history.withArray("messages").addObject().put("role", "assistant").put("content", "answer");
        assertThat(eligibleText(history, true)).isEqualTo("user: hello world\nassistant: answer\n");
        parts.addObject().put("type", "image_url").putObject("image_url").put("url", "https://example.test/a.png");
        assertThat(eligibleText(body, true)).isNull();
    }

    @Test
    void textBlocksRespectValidationBoundsAndPolicyScopedKeys() {
        var body = request("original");
        var message = (ObjectNode) body.path("messages").get(0);
        var parts = message.putArray("content");
        parts.addObject().put("type", "text").put("text", "a".repeat(1024));
        var enabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95, true));
        var disabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95));
        assertThat(LlmExactChatCache.eligible(request("ordinary text"))).isTrue();
        assertThat(eligibleText(body, true)).hasSize(1024);
        assertThat(LlmExactChatCache.key(body, "caller", List.of(CHAT), disabled))
                .isNull();
        assertThat(LlmExactChatCache.key(body, "caller", List.of(CHAT), 5)).isNull();
        var key = LlmExactChatCache.key(body, "caller", List.of(CHAT), enabled);
        assertThat(key).isNotNull();
        assertThat(LlmExactChatCache.key(body, null, List.of(CHAT), enabled)).isNull();
        assertThat(LlmExactChatCache.key(body, "other", List.of(CHAT), enabled)).isNotEqualTo(key);
        assertThat(LlmExactChatCache.key(body, "caller", List.of(CHAT), LlmRegistry.ChatPolicy.DISABLED))
                .isNull();
        parts.addObject().put("type", "text").put("text", "b");
        assertThat(eligibleText(body, true)).isNull();
        assertThat(LlmExactChatCache.key(body, "caller", List.of(CHAT), enabled))
                .isNull();

        parts.removeAll();
        assertThat(eligibleText(body, true)).isNull();
        var part = parts.addObject().put("type", "text").put("text", " ");
        assertThat(eligibleText(body, true)).isNull();
        part.put("text", "\ud800");
        assertThat(eligibleText(body, true)).isNull();
        part.put("text", "valid").put("unknown", true);
        assertThat(eligibleText(body, true)).isNull();
        part.remove("unknown");
        part.putNull("text");
        assertThat(eligibleText(body, true)).isNull();
        parts.removeAll().add("not an object");
        assertThat(eligibleText(body, true)).isNull();
    }

    @Test
    void rejectsUnpairedSurrogatesSplitAcrossAdjacentTextBlocks() {
        var body = request("original");
        var message = (ObjectNode) body.path("messages").get(0);
        var parts = message.putArray("content");
        parts.addObject().put("type", "text").put("text", "hi " + (char) 0xD83D);
        parts.addObject().put("type", "text").put("text", (char) 0xDE03 + " there");
        assertThat(eligibleText(body, true)).isNull();

        var enabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95, true));
        assertThat(LlmExactChatCache.key(body, "caller", List.of(CHAT), enabled))
                .isNull();

        parts.removeAll().addObject().put("type", "text").put("text", "hi 😃 there");
        assertThat(eligibleText(body, true)).isEqualTo("hi 😃 there");
    }

    private static final Route CHAT = route("team", "chat", 1, 2, Capability.CHAT);
    private static final Route EMBED = route("team", "embed", 3, 4, Capability.EMBEDDINGS);

    @Test
    void checksCancellationAndDeadlineBeforeDeliveringAPromotedHit() throws Exception {
        var timeout = Duration.ofSeconds(5);
        try (var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536)) {
            var closed = new RequestAbortSignal() {
                @Override
                public boolean isAborted() {
                    return true;
                }

                @Override
                public CompletableFuture<Void> whenAborted() {
                    return CompletableFuture.completedFuture(null);
                }
            };
            OpenAiApi.requireCacheDelivery(adapter, RequestAbortSignal.NONE, adapter.deadline());
            long expired = System.nanoTime();
            assertThatThrownBy(() -> OpenAiApi.requireCacheDelivery(adapter, RequestAbortSignal.NONE, expired))
                    .isInstanceOf(HttpTimeoutException.class);
            assertThatThrownBy(() -> OpenAiApi.requireCacheDelivery(adapter, closed, adapter.deadline()))
                    .isExactlyInstanceOf(IOException.class)
                    .hasMessage("Request aborted");
            assertThatThrownBy(() -> OpenAiApi.requireCacheDelivery(adapter, closed, expired))
                    .isExactlyInstanceOf(IOException.class)
                    .hasMessage("Request aborted");
        }
    }

    @Test
    void probeChecksHistoryConsentBeforeOfferingEmbeddingWork() throws InterruptedException {
        var probe = new LlmSemanticProbe(null, null, null);
        var history = request("private instruction");
        history.withArray("messages").addObject().put("role", "assistant").put("content", "reply");
        var disabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95));
        var enabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95, true));
        assertThat(probe.lookup(
                        null,
                        List.of(CHAT),
                        LlmRegistry.ChatPolicy.DISABLED,
                        history,
                        "req",
                        RequestAbortSignal.NONE,
                        0,
                        null,
                        null,
                        false))
                .isNull();
        assertThat(probe.lookup(
                        null,
                        List.of(CHAT),
                        disabled,
                        history,
                        "req",
                        RequestAbortSignal.NONE,
                        Long.MAX_VALUE,
                        null,
                        null,
                        false))
                .isNull();
        assertThat(probe.lookup(
                        null, List.of(CHAT), enabled, history, "req", RequestAbortSignal.NONE, 0, null, null, false))
                .isNull();
    }

    @Test
    void formatsSingleUserOnlyWithExplicitConsentAndWithoutEnablingHistory() {
        var defaults = new Settings("embed", 0.95);
        var input = defaults.toJson().put("include_user_role", true);
        var enabled = Settings.parse(input);
        assertThat(enabled.toJson()).isEqualTo(input);
        assertThat(Settings.parse(defaults.toJson().put("include_user_role", false)))
                .isEqualTo(defaults);
        assertThat(defaults.toJson().has("include_user_role")).isFalse();
        assertThatThrownBy(() -> Settings.parse(defaults.toJson().putNull("include_user_role")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(defaults.toJson().put("include_user_role", "true")))
                .isInstanceOf(IllegalArgumentException.class);
        var body = request("a\\b\nassistant: x");
        var original = body.deepCopy();
        assertThat(eligibleText(body, defaults)).isEqualTo("a\\b\nassistant: x");
        assertThat(eligibleText(body, new Settings("embed", 0.95, true))).isEqualTo("a\\b\nassistant: x");
        String expected = "user: a\\\\b\\nassistant: x\n";
        assertThat(eligibleText(body, enabled)).isEqualTo(expected);
        var policy = new LlmRegistry.ChatPolicy(6, null, 60, null, null, enabled);
        assertThat(LlmSemanticChatCache.query(body, "caller", List.of(CHAT), policy, EMBED)
                        .text())
                .isEqualTo(expected);
        assertThat(body).isEqualTo(original);
        assertThat(eligibleText(request("x".repeat(1017)), enabled)).hasSize(1024);
        assertThat(eligibleText(request("x".repeat(1018)), enabled)).isNull();
        assertThat(eligibleText(request("x".repeat(1016) + "\n"), enabled)).isNull();
        assertThat(eligibleText(request("  "), enabled)).isNull();
        var system = request("private instruction");
        ((ObjectNode) system.path("messages").get(0)).put("role", "system");
        assertThat(eligibleText(system, enabled)).isNull();
        var both = Settings.parse(input.put("include_history", true));
        body.withArray("messages").addObject().put("role", "assistant").put("content", "reply");
        assertThat(eligibleText(body, enabled)).isNull();
        assertThat(eligibleText(body, both)).isEqualTo(expected + "assistant: reply\n");
        var parts = ((ObjectNode) original.path("messages").get(0)).putArray("content");
        parts.addObject().put("type", "text").put("text", "ab");
        parts.addObject().put("type", "text").put("text", "cd");
        assertThat(eligibleText(original, enabled)).isNull();
        assertThat(eligibleText(original, both)).isEqualTo("user: abcd\n");
        parts.addObject().put("type", "image_url");
        assertThat(eligibleText(original, both)).isNull();
    }

    @Test
    void validatesSettingsAndRoundTripsOnlyKnownFields() {
        var settings = new Settings("embedding-model-id", 0.975);
        assertThat(Settings.parse(settings.toJson())).isEqualTo(settings);
        var history = settings.toJson().put("include_history", true);
        assertThat(Settings.parse(history).toJson().path("include_history").booleanValue())
                .isTrue();
        assertThat(settings.includeHistory()).isFalse();
        assertThat(Settings.parse(settings.toJson().put("include_history", false))
                        .includeHistory())
                .isFalse();
        assertThatThrownBy(() -> Settings.parse(settings.toJson().putNull("include_history")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(settings.toJson().put("include_history", "true")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new Settings("model", 0.95).threshold()).isEqualTo(0.95);
        assertThat(new Settings("model", 1).threshold()).isEqualTo(1);
        assertThatThrownBy(() -> new Settings("model", 0.949)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings("model", 1.001)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings("model", Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings("model\n", 0.99)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(settings.toJson().put("threshold", "0.99")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(settings.toJson().put("unknown", true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Settings.parse(JSON.createArrayNode())).isInstanceOf(IllegalArgumentException.class);
        var missingModel = settings.toJson();
        missingModel.remove("embedding_model_id");
        assertThatThrownBy(() -> Settings.parse(missingModel)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void limitsEligibleTextBeforeResolutionAndDoesNotExposePromptInQueryToString() {
        var textOnly = request("unit-test-private-prompt");
        assertThat(eligibleText(textOnly)).isEqualTo("unit-test-private-prompt");
        assertThat(query(textOnly)).hasToString("Semantic Chat cache query");
        assertThat(textOnly.path("messages").get(0).path("content").textValue()).isEqualTo("unit-test-private-prompt");
        assertThat(eligibleText(request("a".repeat(1024)))).hasSize(1024);
        assertThat(eligibleText(request("a".repeat(1025)))).isNull();
        assertThat(eligibleText(request(" \t"))).isNull();
        assertThat(eligibleText(request("\ud800"))).isNull();
        assertThat(eligibleText(request("something").put("stream", true))).isNull();
        var toolRequest = request("tool call");
        toolRequest.putArray("tools").addObject().put("type", "function");
        assertThat(eligibleText(toolRequest)).isNull();
        var multimodal = request("multimodal");
        ((ObjectNode) multimodal.path("messages").get(0))
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "typed part");
        assertThat(eligibleText(multimodal)).isNull();
        var history = request("history");
        history.withArray("messages").addObject().put("role", "assistant").put("content", "response");
        assertThat(eligibleText(history)).isNull();
        assertThat(LlmSemanticChatCache.eligibleText(history, true)).isEqualTo("user: history\nassistant: response\n");
        var instruction = request("instruction");
        ((ObjectNode) instruction.path("messages").get(0)).put("role", "system");
        assertThat(eligibleText(instruction)).isNull();
        assertThat(LlmSemanticChatCache.eligibleText(instruction, true)).isEqualTo("system: instruction\n");
    }

    @Test
    void semanticHistoryPreservesRolesBoundariesAndRequestIsolation() {
        var first = request("first\nassistant: forged");
        first.withArray("messages").addObject().put("role", "assistant").put("content", "reply\\text");
        var second = request("paraphrase");
        second.withArray("messages").addObject().put("role", "assistant").put("content", "another reply");
        var original = first.deepCopy();
        assertThat(LlmSemanticChatCache.eligibleText(first, true))
                .isEqualTo("user: first\\nassistant: forged\nassistant: reply\\\\text\n");
        assertThat(queryHistory(first).namespace())
                .isEqualTo(queryHistory(second).namespace());
        var enabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95, true));
        var disabled = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95));
        assertThat(LlmSemanticChatCache.eligibleText(first, enabled.semanticCache()))
                .isEqualTo(LlmSemanticChatCache.eligibleText(first, true));
        assertThat(LlmSemanticChatCache.eligibleText(first, disabled.semanticCache()))
                .isNull();
        assertThat(LlmSemanticChatCache.query(first, "caller", List.of(CHAT), enabled, EMBED)
                        .namespace())
                .isEqualTo(queryHistory(first).namespace());
        assertThat(LlmSemanticChatCache.query(first, "caller", List.of(CHAT), disabled, EMBED))
                .isNull();
        assertThat(first).isEqualTo(original);
        var otherRole = second.deepCopy();
        ((ObjectNode) otherRole.path("messages").get(1)).put("role", "system");
        assertThat(queryHistory(otherRole).namespace())
                .isNotEqualTo(queryHistory(second).namespace());
        assertThat(query(request("single")).namespace())
                .isNotEqualTo(queryHistory(second).namespace());
        var empty = JSON.createObjectNode();
        empty.putArray("messages");
        assertThat(eligibleText(empty)).isNull();
        assertThat(LlmSemanticChatCache.eligibleText(empty, true)).isNull();
        var blank = request(" ");
        blank.withArray("messages").addObject().put("role", "assistant").put("content", "\t");
        assertThat(LlmSemanticChatCache.eligibleText(blank, true)).isNull();
        assertThat(LlmSemanticChatCache.eligibleText(request("x".repeat(1025)), true))
                .isNull();
        assertThat(LlmSemanticChatCache.eligibleText(request("\ud800"), true)).isNull();
        var oversizedMessage = request("x".repeat(1025));
        oversizedMessage
                .withArray("messages")
                .addObject()
                .put("role", "assistant")
                .put("content", "reply");
        assertThat(LlmSemanticChatCache.eligibleText(oversizedMessage, true)).isNull();
        var oversizedTranscript = request("x".repeat(1000));
        oversizedTranscript
                .withArray("messages")
                .addObject()
                .put("role", "assistant")
                .put("content", "y".repeat(30));
        assertThat(LlmSemanticChatCache.eligibleText(oversizedTranscript, true)).isNull();
        var invalidUnicode = request("\ud800");
        invalidUnicode
                .withArray("messages")
                .addObject()
                .put("role", "assistant")
                .put("content", "reply");
        assertThat(LlmSemanticChatCache.eligibleText(invalidUnicode, true)).isNull();
    }

    @Test
    void scopesByCallerTeamPolicyGenerationOptionsAndBothModelRevisions() {
        var request = request("first").put("temperature", 0.4);
        var similar = JSON.createObjectNode().put("temperature", 0.4);
        similar.setAll(request("second"));
        var expected = query(request).namespace();
        assertThat(query(similar).namespace()).isEqualTo(expected);
        assertThat(query(similar.deepCopy().put("temperature", 0.5)).namespace())
                .isNotEqualTo(expected);
        assertThat(query(similar.deepCopy().put("max_tokens", 10)).namespace()).isNotEqualTo(expected);
        assertThat(LlmSemanticChatCache.query(similar, "other caller", List.of(CHAT), 5, EMBED)
                        .namespace())
                .isNotEqualTo(expected);
        assertThat(LlmSemanticChatCache.query(similar, "caller", List.of(CHAT), 6, EMBED)
                        .namespace())
                .isNotEqualTo(expected);
        var callerPolicy = new LlmRegistry.ChatPolicy(5, null, 60, null, null, new Settings("embed", 0.95, true));
        var teamPolicy = new LlmRegistry.ChatPolicy(
                5,
                null,
                60,
                null,
                null,
                new Settings("embed", 0.95, true),
                null,
                null,
                null,
                LlmRegistry.CacheBackend.AUTO,
                LlmRegistry.CacheScope.TEAM);
        var callerNamespace = LlmSemanticChatCache.query(similar, "caller", List.of(CHAT), callerPolicy, EMBED)
                .namespace();
        var otherCallerNamespace = LlmSemanticChatCache.query(
                        similar, "other caller", List.of(CHAT), callerPolicy, EMBED)
                .namespace();
        assertThat(otherCallerNamespace).isNotEqualTo(callerNamespace);
        var teamNamespace = LlmSemanticChatCache.query(similar, "caller", List.of(CHAT), teamPolicy, EMBED)
                .namespace();
        var otherTeamNamespace = LlmSemanticChatCache.query(similar, "other caller", List.of(CHAT), teamPolicy, EMBED)
                .namespace();
        assertThat(otherTeamNamespace).isEqualTo(teamNamespace);
        assertThat(teamNamespace).isNotEqualTo(callerNamespace);
        assertThat(LlmSemanticChatCache.query(similar, "caller", List.of(CHAT), 5, CHAT))
                .isNull();
        assertThat(LlmSemanticChatCache.query(
                        similar, "caller", List.of(CHAT), 5, route("other", "embed", 3, 4, Capability.EMBEDDINGS)))
                .isNull();
        assertThat(LlmSemanticChatCache.query(
                                similar,
                                "caller",
                                List.of(CHAT),
                                5,
                                route("team", "embed", 3, 5, Capability.EMBEDDINGS))
                        .namespace())
                .isNotEqualTo(expected);
        assertThat(LlmSemanticChatCache.query(
                                similar,
                                "caller",
                                List.of(CHAT),
                                5,
                                route("team", "replacement", 3, 4, Capability.EMBEDDINGS))
                        .namespace())
                .isNotEqualTo(expected);
        assertThat(LlmSemanticChatCache.query(
                                similar, "caller", List.of(route("team", "chat", 2, 2, Capability.CHAT)), 5, EMBED)
                        .namespace())
                .isNotEqualTo(expected);
        assertThat(LlmSemanticChatCache.query(similar, null, List.of(CHAT), 5, EMBED))
                .isNull();
    }

    @Test
    void selectsClosestCosineMatchAndReplaysARealExactEntryWithFreshId() {
        var semantic = new LlmSemanticChatCache();
        var exact = new LlmExactChatCache();
        var primary = request("a prompt with a reusable response");
        var primaryKey = LlmExactChatCache.key(primary, "caller", List.of(CHAT), 5);
        var answer = GatewayResponse.json(
                200,
                """
                {"id":"upstream","created":1,"object":"chat.completion","model":"chat",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"a reusable answer"},"finish_reason":"stop"}]}
                """);
        assertThat(exact.put(primaryKey, answer, 60)).isTrue();
        assertThat(exact.put(new Key("errors are not cached"), GatewayResponse.empty(502), 60))
                .isFalse();
        var otherKey = new Key("less similar response");
        semantic.put(query(primary), vector(1, 0), primaryKey, 60);
        semantic.put(query(request("another prompt")), vector(0.96, 0.28), otherKey, 60);
        var paraphrase = query(request("different wording for same prompt"));
        var match = semantic.find(paraphrase, vector(33, 1), 0.95);
        assertThat(match.key()).isEqualTo(primaryKey);
        assertThat(match.similarity()).isCloseTo(33 / Math.hypot(33, 1), org.assertj.core.data.Offset.offset(1e-12));
        var response = OpenAiChatJson.object(exact.get(match.key()).body());
        assertThat(response.path("id").textValue()).startsWith("chatcmpl-").isNotEqualTo("upstream");
        assertThat(response.path("choices")
                        .get(0)
                        .path("message")
                        .path("content")
                        .textValue())
                .isEqualTo("a reusable answer");
        assertThat(semantic.find(paraphrase, vector(0, 1), 0.95)).isNull();
        assertThat(semantic.find(paraphrase, vector(1, 0), 1).key()).isEqualTo(primaryKey);
        semantic.remove(primaryKey);
        assertThat(semantic.find(paraphrase, vector(1, 0), 1)).isNull();
    }

    @Test
    void exactReplacementDropsOnlyTheOldVectorAndCannotPromoteAnEarlierHit() {
        var cache = new LlmExactChatCache();
        var key = new Key("original");
        var requested = new Key("paraphrase");
        var original = new LlmSemanticProbe.Result(query(request("hello")), vector(1, 0));
        var updated = new LlmSemanticProbe.Result(query(request("hello")), vector(0, 1));
        var backend = LlmRegistry.CacheBackend.MEMORY;
        assertThat(cache.put(key, completion("first"), 60, backend, original)).isTrue();
        var pinned = cache.readSimilar(original, 1);
        assertThat(pinned.key()).isEqualTo(key);
        assertThat(cache.put(key, GatewayResponse.empty(502), 60, backend, updated))
                .isFalse();
        assertThat(cache.readSimilar(original, 1)).isNotNull();
        assertThat(cache.readSimilar(updated, 1)).isNull();

        assertThat(cache.put(key, completion("second"), 60, backend, updated)).isTrue();
        assertThat(cache.readSimilar(original, 1)).isNull();
        assertThat(content(cache.readSimilar(updated, 1).hit().response())).isEqualTo("second");
        assertThat(content(pinned.hit().response())).isEqualTo("first");
        cache.promote(pinned.key(), requested, pinned.hit());
        assertThat(cache.get(requested)).isNull();
        // A successful exact refresh without an embedding must not inherit any vector.
        assertThat(cache.put(key, completion("exact only"), 60)).isTrue();
        assertThat(cache.readSimilar(updated, 1)).isNull();
        assertThat(content(cache.get(key))).isEqualTo("exact only");
    }

    @Test
    void bytePressureDropsTheEvictedReplyFromSemanticRanking() {
        var cache = new LlmExactChatCache(10, 510, System::nanoTime);
        var old = new Key("old");
        var live = new Key("live");
        var first = new LlmSemanticProbe.Result(query(request("old")), vector(1, 0));
        var second = new LlmSemanticProbe.Result(query(request("live")), vector(1, 0.1));
        var backend = LlmRegistry.CacheBackend.MEMORY;
        assertThat(cache.put(old, completion("a".repeat(70)), 60, backend, first))
                .isTrue();
        assertThat(cache.put(live, completion("b".repeat(70)), 60, backend, second))
                .isTrue();
        assertThat(cache.get(old)).isNotNull();
        assertThat(cache.get(live)).isNotNull();
        assertThat(cache.put(new Key("extra"), completion("c".repeat(70)), 60)).isTrue();
        assertThat(cache.get(old)).isNull();
        assertThat(cache.readSimilar(first, 1)).isNull();
        assertThat(cache.readSimilar(first, 0.98).key()).isEqualTo(live);
    }

    @Test
    void semanticSelectionAndExactReplayShareOneDeadlineAfterPromotion() {
        var ticker = new AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(1));
        var cache = new LlmExactChatCache(2, 1024, ticker::get);
        var source = new Key("source");
        var target = new Key("paraphrase");
        var lookup = new LlmSemanticProbe.Result(query(request("source")), vector(1, 0));
        assertThat(cache.put(source, completion("original"), 2, LlmRegistry.CacheBackend.MEMORY, lookup))
                .isTrue();
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(2) - 1);
        var match = cache.readSimilar(lookup, 1);
        cache.promote(match.key(), target, match.hit());
        assertThat(content(cache.get(target))).isEqualTo("original");
        assertThat(cache.readSimilar(lookup, 1).key()).isEqualTo(source);
        ticker.incrementAndGet();
        assertThat(cache.readSimilar(lookup, 1)).isNull();
        assertThat(cache.get(source)).isNull();
        assertThat(cache.get(target)).isNull();
    }

    private static GatewayResponse completion(String text) {
        return GatewayResponse.json(
                200,
                """
                {"id":"original","created":1,"object":"chat.completion","model":"chat",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}]}
                """
                        .formatted(text));
    }

    private static String content(GatewayResponse response) {
        return OpenAiChatJson.object(response.body())
                .at("/choices/0/message/content")
                .textValue();
    }

    @Test
    void sevenDaySemanticEntriesExpireWithoutRenewal() {
        var ticker = new AtomicLong(0);
        var semantic = new LlmSemanticChatCache(ticker::get);
        var query = query(request("a prompt"));
        var key = new Key("seven-day entry");
        semantic.put(query, vector(1, 0), key, 604800);
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(604799));
        assertThat(semantic.find(query, vector(1, 0), 1).key()).isEqualTo(key);
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertThat(semantic.find(query, vector(1, 0), 1)).isNull();
        semantic.put(query, vector(1, 0), key, 604801);
        assertThat(semantic.find(query, vector(1, 0), 1)).isNull();
    }

    @Test
    void rejectsInvalidAndStaleVectorsAndDoesNotRenewTtlOnHit() {
        var ticker = new AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(3));
        var semantic = new LlmSemanticChatCache(ticker::get);
        var query = query(request("a prompt"));
        var key = new Key("valid exact key");
        semantic.put(query, vector(0, 0), key, 60);
        assertThat(semantic.find(query, vector(1, 0), 1)).isNull();
        var normalized = vector(0.5, -0.25);
        semantic.put(query, normalized, key, 4);
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThat(semantic.find(query, vector(2, -1), 1).key()).isEqualTo(key);
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThat(semantic.find(query, normalized, 1)).isNull();
        semantic.put(query, normalized, key, 60);
        assertThat(semantic.find(query, vector(1, 0, 0), 0.95)).isNull();
        assertThat(semantic.find(query, normalized, 1)).isNull();
        assertThat(vector(Double.MAX_VALUE)).isNull();
        assertThat(vector(Double.NaN)).isNull();
        assertThat(LlmSemanticChatCache.vector(GatewayResponse.json(200, "{}"))).isNull();
        assertThat(
                        LlmSemanticChatCache.vector(
                                GatewayResponse.json(
                                        200,
                                        """
                {"object":"list","data":[{"object":"embedding","index":1,"embedding":[1]}]}
                """)))
                .isNull();
        var tooManyDimensions = new double[3073];
        tooManyDimensions[0] = 1;
        assertThat(vector(tooManyDimensions)).isNull();
    }

    @Test
    void boundsPartitionsAndTotalEntriesByRecency() {
        var cache = new LlmSemanticChatCache();
        var query = query(request("one caller"));
        var touched = new Key("touched");
        var evicted = new Key("evicted");
        cache.put(query, vector(1, 0), touched, 60);
        cache.put(query, vector(0, 1), evicted, 60);
        for (int i = 2; i < 32; i++) cache.put(query, vector(-1, 0), new Key("partition-" + i), 60);
        assertThat(cache.find(query, vector(1, 0), 1).key()).isEqualTo(touched);
        cache.put(query, vector(-1, 0), new Key("partition-32"), 60);
        assertThat(cache.find(query, vector(0, 1), 1)).isNull();
        assertThat(cache.find(query, vector(1, 0), 1).key()).isEqualTo(touched);

        cache = new LlmSemanticChatCache();
        var vector = vector(1, 0);
        cache.put(query, vector, evicted, 60);
        for (int i = 0; i < 256; i++) {
            var namespace = LlmSemanticChatCache.query(request("text"), "caller-" + i, List.of(CHAT), 5, EMBED);
            cache.put(namespace, vector, new Key("cache-" + i), 60);
        }
        assertThat(cache.find(query, vector, 1)).isNull();
        var last = LlmSemanticChatCache.query(request("text"), "caller-255", List.of(CHAT), 5, EMBED);
        assertThat(cache.find(last, vector, 1).key()).isEqualTo(new Key("cache-255"));
    }

    @Test
    void putExpiresStaleCandidateWithoutEvictingLiveEntriesAndKeepsNewest() {
        var ticker = new AtomicLong(0);
        var semantic = new LlmSemanticChatCache(ticker::get);
        var query = query(request("a prompt"));
        var live = new Key("live survivor");
        var expiring = new Key("expiring candidate");
        semantic.put(query, vector(1, 0), live, 60);
        semantic.put(query, vector(0, 1), expiring, 2);
        for (int i = 0; i < 30; i++) semantic.put(query, vector(-1, 0), new Key("partition-" + i), 60);
        ticker.addAndGet(TimeUnit.SECONDS.toNanos(2));
        var newest = new Key("new live candidate");
        semantic.put(query, vector(0, -1), newest, 60);
        assertThat(semantic.find(query, vector(1, 0), 1).key()).isEqualTo(live);
        assertThat(semantic.find(query, vector(0, 1), 1)).isNull();
        assertThat(semantic.find(query, vector(0, -1), 1).key()).isEqualTo(newest);
    }

    @Test
    void independentlyEncodedSharedVectorScoresExactlyOneAndStaysBounded() {
        var query = query(request("diagonal"));
        var key = new Key("shared diagonal");
        var memory = new LlmSemanticChatCache();
        memory.put(query, vector(1, 1), key, 60);
        assertThat(memory.find(query, vector(1, 1), 1).key()).isEqualTo(key);

        byte[] identical = vector(1, 1).sharedBytes();
        var diagonal = vector(1, 1);
        assertThat(diagonal.sharedSimilarity(identical)).isEqualTo(1.0);

        var near = vector(1, 1.0001);
        assertThat(diagonal.sharedSimilarity(near.sharedBytes()))
                .isLessThan(1.0)
                .isGreaterThan(0.99);
        assertThat(near.sharedSimilarity(identical)).isLessThan(1.0).isGreaterThan(0.99);
        assertThat(memory.find(query, near, 1)).isNull();
        assertThat(memory.find(query, near, 0.99).key()).isEqualTo(key);

        assertThat(diagonal.sharedSimilarity(vector(-1, -1).sharedBytes())).isLessThan(0.0);
        byte[] nonFinite = java.nio.ByteBuffer.allocate(8)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putFloat(Float.NaN)
                .putFloat(Float.POSITIVE_INFINITY)
                .array();
        byte[] zero = new byte[8];
        for (byte[] invalid : new byte[][] {
            null,
            new byte[7],
            new byte[9],
            new byte[0],
            nonFinite,
            zero,
            vector(1, 1, 0).sharedBytes()
        })
            assertThat(diagonal.sharedSimilarity(invalid))
                    .as(java.util.Arrays.toString(invalid))
                    .isNaN();
    }

    @Test
    void aDistinctVectorWhoseDotProductRoundsToOneIsNotAnExactMatch() {
        var semantic = new LlmSemanticChatCache();
        var query = query(request("unit vector"));
        var key = new Key("unit vector");
        semantic.put(query, vector(1, 0), key, 60);
        // Adding 1e-18 to 1 rounds to 1, so the dot product alone cannot decide the strict threshold.
        var distinct = vector(1, 1e-9);
        assertThat(semantic.find(query, distinct, 1)).isNull();
        var near = semantic.find(query, distinct, Math.nextDown(1.0));
        assertThat(near).isNotNull();
        assertThat(near.key()).isEqualTo(key);
        assertThat(near.similarity()).isLessThan(1.0);
        assertThat(semantic.find(query, vector(2, 0), 1).key()).isEqualTo(key);
        assertThat(semantic.find(query, vector(1, -0.0), 1).key()).isEqualTo(key);
        semantic.put(query, vector(1, 1), key, 60);
        assertThat(semantic.find(query, vector(3, 3), 1)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void dimensionChangeOnPutEvictsOnlyThatCallerNamespace(int lookupDimensions) {
        var ticker = new AtomicLong(0);
        var semantic = new LlmSemanticChatCache(ticker::get);
        var callerA = LlmSemanticChatCache.query(request("a"), "caller-a", List.of(CHAT), 5, EMBED);
        var callerB = LlmSemanticChatCache.query(request("b"), "caller-b", List.of(CHAT), 5, EMBED);
        var staleA = new Key("a two-dimensional");
        var freshA = new Key("a three-dimensional");
        var bKey = new Key("b two-dimensional");
        semantic.put(callerA, vector(1, 0), staleA, 60);
        semantic.put(callerB, vector(1, 0), bKey, 60);
        semantic.put(callerA, vector(1, 0, 0), freshA, 60);
        // A lookup also discards incompatible dimensions, so probe each on a fresh cache.
        if (lookupDimensions == 2) {
            assertThat(semantic.find(callerA, vector(1, 0), 1)).isNull();
        } else {
            assertThat(semantic.find(callerA, vector(1, 0, 0), 1).key()).isEqualTo(freshA);
        }
        assertThat(semantic.find(callerB, vector(1, 0), 1).key()).isEqualTo(bKey);
    }

    private static Vector vector(double... dimensions) {
        var response = JSON.createObjectNode().put("object", "list");
        var values = response.putArray("data")
                .addObject()
                .put("object", "embedding")
                .put("index", 0)
                .putArray("embedding");
        for (double value : dimensions) values.add(value);
        return LlmSemanticChatCache.vector(OpenAiApi.json(200, response));
    }

    private static ObjectNode request(String text) {
        var request = JSON.createObjectNode().put("model", "chat");
        request.putArray("messages").addObject().put("role", "user").put("content", text);
        return request;
    }

    private static Query query(ObjectNode request) {
        return LlmSemanticChatCache.query(request, "caller", List.of(CHAT), 5, EMBED);
    }

    private static Query queryHistory(ObjectNode request) {
        return LlmSemanticChatCache.query(request, "caller", List.of(CHAT), 5, EMBED, true);
    }

    private static Route route(
            String team, String alias, long modelVersion, long providerVersion, Capability capability) {
        return new Route(
                team,
                alias,
                alias + "-id",
                modelVersion,
                "provider",
                providerVersion,
                "https://example.test/v1",
                0,
                "openai",
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "upstream",
                capability);
    }
}
