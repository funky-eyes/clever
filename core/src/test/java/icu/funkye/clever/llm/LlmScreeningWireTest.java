package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmExternalChatInspector.Config;
import static icu.funkye.clever.llm.LlmScreeningServiceTest.ALI_AI;
import static icu.funkye.clever.llm.LlmScreeningServiceTest.ALI_TEXT;
import static icu.funkye.clever.llm.LlmScreeningServiceTest.AZURE;
import static icu.funkye.clever.llm.LlmScreeningServiceTest.TEXT;
import static icu.funkye.clever.llm.LlmScreeningServiceTest.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(20)
class LlmScreeningWireTest {
    private static final String KEY = "example-private-key";
    private static final String SIGNING =
            """
            {"access_key_id":"EXAMPLE12345678","secret_access_key":"example-private-key"}
            """
                    .strip();
    private static final String ALLOW =
            """
            {"userPromptAnalysis":{"attackDetected":false},"documentsAnalysis":[]}
            """;
    private static final String DENY =
            """
            {"userPromptAnalysis":{"attackDetected":false},"documentsAnalysis":[{"attackDetected":true}]}
            """;

    @Test
    void optInOpenAiModerationJoinsSelectedTextAndSupportsIndependentOutputFailurePolicy() throws Exception {
        try (var f = new Fixture()) {
            var config = LlmScreeningServiceTest.openAiOptions();
            f.reply = r -> "{\"results\":[{\"flagged\":true}]}";
            f.refused(config, KEY, "a", "b");
            assertThat(f.sent).hasSize(1);
            var first = f.sent.getFirst();
            assertThat(first.uri()).isEqualTo("/v1/moderations");
            assertThat(first.auth()).isEqualTo("Bearer " + KEY);
            assertThat(first.key()).isNull();
            assertThat(first.body()).doesNotContain(KEY);
            assertThat(first.json().path("model").asText()).isEqualTo("omni-moderation-latest");
            assertThat(first.json().path("input").asText()).isEqualTo("a\nb");
            assertThat(f.blocked(config, OUTPUT, KEY, "answer")).isTrue();
            f.reply = r -> "{\"results\":[{\"flagged\":false}]}";
            assertThat(f.blocked(config, OUTPUT, KEY, "answer")).isFalse();
            for (String response : List.of(
                    "{}",
                    "{\"results\":{}}",
                    "{\"results\":[]}",
                    "{\"results\":[null]}",
                    "{\"results\":[{\"flagged\":\"false\"}]}",
                    "{\"results\":[{\"flagged\":false},{\"flagged\":true}]}",
                    "{\"error\":{\"message\":\"private\"},\"results\":[{\"flagged\":false}]}"))
                f.unavailable(config, KEY, response);
            assertThat(f.input(config, KEY, prompt("secret"))).isTrue();
            assertThatThrownBy(() -> f.input(config.put("fail_open", false), KEY, prompt("secret")))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(503));
            assertThatThrownBy(() -> f.blocked(config, OUTPUT, KEY, "secret"))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
        }
    }

    @Test
    void explicitThresholdsCompareOnlyRequestedScoresAndDoNotDiscardAPositiveFinding() throws Exception {
        try (var f = new Fixture()) {
            var config = LlmScreeningServiceTest.openAiOptions();
            var settings = config.withObjectProperty("moderation");
            settings.put("endpoint", "https://checks.example.org/custom/v1").put("model", "safety-v2");
            var scores = settings.putObject("category_thresholds").put("self-harm/intent", 0.3);
            String reply =
                    "{\"results\":[{\"flagged\":true,\"category_scores\":{\"unlisted\":1,\"self-harm/intent\":0.29}}]}";
            f.reply = r -> reply;
            assertThat(f.blocked(config, INPUT, KEY, "ok")).isFalse();
            var first = f.sent.getFirst();
            assertThat(first.uri()).isEqualTo("/custom/v1/moderations");
            assertThat(first.json().path("model").asText()).isEqualTo("safety-v2");
            assertThat(first.json().propertyNames()).containsExactlyInAnyOrder("model", "input");
            assertThat(first.auth()).isEqualTo("Bearer " + KEY);
            f.reply = r -> reply.replace("true", "false").replace("0.29", "0.3");
            assertThat(f.blocked(config, OUTPUT, KEY, "match")).isTrue();
            scores.put("missing", 0.75);
            f.refused(config, KEY, "match");
            f.unavailable(config, KEY, reply);
            scores.remove("missing");
            for (String score : List.of("1.01", "-1", "false", "null", "\"0.5\""))
                f.unavailable(config, KEY, reply.replace("0.29", score));
            f.unavailable(config, KEY, "{\"results\":[{\"flagged\":false}]}");
        }
    }

    @Test
    void shieldUsesSubscriptionKeyAndInspectsEveryCodePointOnBothSidesOfTheBoundary() throws Exception {
        try (var f = new Fixture()) {
            var config = policy(AZURE);
            f.reply = r -> r.json().path("userPrompt").asText().contains("拒绝") ? DENY : ALLOW;
            String text = "a".repeat(9999) + "😀拒绝";
            assertThat(f.blocked(config, INPUT, KEY, text)).isTrue();
            assertThat(f.sent).hasSize(2);
            var first = f.sent.getFirst();
            assertThat(first.uri()).isEqualTo("/contentsafety/text:shieldPrompt?api-version=2024-09-01");
            assertThat(first.key()).isEqualTo(KEY);
            assertThat(first.auth()).isNull();
            assertThat(first.body()).doesNotContain(KEY);
            assertThat(first.json().path("documents").isArray()).isTrue();
            assertThat(first.json().path("userPrompt").asText()).endsWith("😀");
            assertThat(f.sent.getLast().json().path("userPrompt").asText()).endsWith("拒绝");
            assertThat(f.blocked(config, OUTPUT, KEY, "one", "two")).isFalse();
            assertThat(f.sent.getLast().json().path("userPrompt").asText()).isEqualTo("one\ntwo");
            assertThat(f.checks).hasValue(6);
            f.reply = r -> ALLOW.replace("false", "true");
            assertThat(f.blocked(config, INPUT, KEY, text)).isTrue();
            assertThat(f.sent).hasSize(4);
        }
    }

    @Test
    void azureModerationRequiresCompleteVerdictsHonorsOverridesAndNeverDropsBlocklistHits() throws Exception {
        try (var f = new Fixture()) {
            var config = policy(TEXT).put("severity_threshold", 4).put("halt_on_blocklist_hit", true);
            config.putArray("categories").add("Hate").add("Violence");
            config.putArray("blocklist_names").add("restricted");
            config.putObject("severity_threshold_by_category").put("Hate", 2);
            String ok =
                    """
              {"categoriesAnalysis":[{"category":"Hate","severity":0},{"category":"Violence","severity":2}],"blocklistsMatch":null}
              """;
            f.reply = r -> ok;
            assertThat(f.blocked(config, INPUT, KEY, "a")).isFalse();
            var call = f.sent.getFirst();
            assertThat(call.uri()).isEqualTo("/contentsafety/text:analyze?api-version=2024-09-01");
            assertThat(call.key()).isEqualTo(KEY);
            assertThat(call.json().path("text").asText()).isEqualTo("a");
            assertThat(call.json().path("categories")).isEqualTo(config.path("categories"));
            assertThat(call.json().path("blocklistNames")).isEqualTo(config.path("blocklist_names"));
            assertThat(call.json().path("haltOnBlocklistHit").asBoolean()).isTrue();
            assertThat(call.json().path("outputType").asText()).isEqualTo("FourSeverityLevels");
            for (String reply : List.of(
                    ok.replace(":0", ":2"),
                    ok.replace(":2", ":4"),
                    """
                    {"blocklistsMatch":[{"blocklistName":"restricted"}]}
                    """)) {
                f.reply = r -> reply;
                assertThat(f.blocked(config, OUTPUT, KEY, "b")).isTrue();
            }
            for (String invalid : List.of(
                    "{}",
                    ok.replace(":0", ":-1"),
                    ok.replace(":0", ":8"),
                    ok.replace("Hate", "Violence"),
                    ok.replace("Hate", "Unknown"),
                    ok.replace("null", "{}"))) {
                f.unavailable(config, KEY, invalid);
            }
            var prompt = prompt("one", "two");
            ((ObjectNode) prompt.at("/messages/0")).put("role", "system");
            f.reply = r -> ok;
            f.input(config, KEY, prompt);
            assertThat(f.sent.getLast().json().path("text").asText()).isEqualTo("two");
            f.input(config.put("text_source", "concatenate_all_content"), KEY, prompt);
            assertThat(f.sent.getLast().json().path("text").asText()).isEqualTo("one\ntwo");
        }
    }

    @Test
    void appliesBedrockBearerOrSignedCredentialsWithNoUntrustedHeadersAndNoPlaintextSecret() throws Exception {
        try (var f = new Fixture()) {
            var config = policy("bedrock");
            f.reply = r -> "{\"action\":\"NONE\"}";
            assertThat(f.blocked(config, INPUT, KEY, "hello", "world")).isFalse();
            var first = f.sent.getFirst();
            assertThat(first.uri()).isEqualTo("/guardrail/abc12345/version/1/apply");
            assertThat(first.auth()).isEqualTo("Bearer " + KEY);
            assertThat(first.json().at("/content/1/text/text").asText()).isEqualTo("world");
            assertThat(first.json().path("source").asText()).isEqualTo("INPUT");
            f.reply = r -> "{\"action\":\"GUARDRAIL_INTERVENED\"}";
            assertThat(f.blocked(config, OUTPUT, SIGNING, "answer")).isTrue();
            var signed = f.sent.getLast();
            assertThat(signed.auth())
                    .startsWith("AWS4-HMAC-SHA256 Credential=EXAMPLE12345678/")
                    .contains("/us-east-1/bedrock/aws4_request")
                    .doesNotContain(KEY);
            assertThat(signed.body()).doesNotContain(KEY);
            assertThat(signed.json().path("source").asText()).isEqualTo("OUTPUT");
            f.unavailable(config, KEY, "{\"action\":\"wrong\"}");
        }
    }

    @Test
    void signsAliyunRpcWithDistinctServicesChunkingAndStableOutputSession() throws Exception {
        try (var f = new Fixture()) {
            var text = policy(ALI_TEXT);
            String none = """
                    {"Code":200,"Data":{"RiskLevel":"none"}}
                    """;
            f.reply = r -> r.body().contains("tail") ? none.replace("none", "high") : none;
            assertThat(f.blocked(text, OUTPUT, SIGNING, "a".repeat(2000) + "tail"))
                    .isTrue();
            assertThat(f.sent).hasSize(2);
            var first = f.sent.getFirst();
            assertThat(first.uri()).isEqualTo("/");
            assertThat(first.type()).startsWith("application/x-www-form-urlencoded");
            assertThat(first.auth()).isNull();
            assertThat(first.body()).doesNotContain(KEY);
            assertThat(first.form())
                    .containsEntry("Action", "TextModerationPlus")
                    .containsEntry("Service", "llm_response_moderation")
                    .containsEntry("RegionId", "cn-shanghai")
                    .containsEntry("SignatureMethod", "HMAC-SHA1")
                    .containsEntry("Version", "2022-03-02")
                    .containsEntry("AccessKeyId", "EXAMPLE12345678");
            assertThat(first.form().get("Signature"))
                    .isNotBlank()
                    .isNotEqualTo(f.sent.getLast().form().get("Signature"));
            assertThat(first.params().path("sessionId").asText())
                    .isNotBlank()
                    .isEqualTo(f.sent.getLast().params().path("sessionId").asText());
            f.reply = r -> none.replace("none", "medium");
            assertThat(f.blocked(text, INPUT, SIGNING, "你好 &+")).isFalse();
            assertThat(f.sent.getLast().form()).containsEntry("Service", "llm_query_moderation");
            assertThat(f.sent.getLast().params().has("sessionId")).isFalse();
            assertThat(f.sent.getLast().params().path("content").asText()).isEqualTo("你好 &+");
            assertThat(f.blocked(text.put("risk_level_threshold", "medium"), INPUT, SIGNING, "x"))
                    .isTrue();
            var ai = policy(ALI_AI);
            String pass = """
                    {"Code":200,"Data":{"Suggestion":"pass"}}
                    """;
            f.reply = r -> pass;
            assertThat(f.blocked(ai, INPUT, SIGNING, "abc")).isFalse();
            assertThat(f.sent.getLast().form())
                    .containsEntry("Action", "MultiModalGuard")
                    .containsEntry("Service", "query_security_check_pro");
            f.reply = r -> pass.replace("pass", "watch");
            assertThat(f.blocked(ai, OUTPUT, SIGNING, "abc")).isFalse();
            var last = f.sent.getLast();
            assertThat(last.form()).containsEntry("Service", "response_security_check_pro");
            assertThat(last.params().path("chatId").asText())
                    .isNotBlank()
                    .isEqualTo(last.params().path("sessionId").asText());
            ai.put("service_level", "basic");
            f.reply = r -> pass.replace("pass", "block");
            assertThat(f.blocked(ai, INPUT, SIGNING, "abc")).isTrue();
            assertThat(f.sent.getLast().form()).containsEntry("Service", "query_security_check");
            f.reply = r -> pass.replace("pass", "mask");
            assertThat(f.blocked(ai, OUTPUT, SIGNING, "abc")).isTrue();
            assertThat(f.sent.getLast().form()).containsEntry("Service", "response_security_check");
            for (String malformed : List.of(
                    "{}", pass.replace("200", "500"), pass.replace("pass", "unknown"), pass.replace("200", "\"200\"")))
                f.unavailable(ai, SIGNING, malformed);
            f.unavailable(text, SIGNING, none.replace("none", "unknown"));
        }
    }

    @Test
    void optInCustomHookNeedsANonblankAliasBeforeAnyDispatch() throws Exception {
        try (var f = new Fixture()) {
            var config = Config.parse(policy("custom").put("include_model", true));
            for (String alias : new String[] {null, "", "  "}) {
                assertThatThrownBy(() -> f.inspector.review(
                                INPUT,
                                config,
                                KEY,
                                List.of("example"),
                                Fixture.deadline(),
                                RequestAbortSignal.NONE,
                                f.checks::incrementAndGet,
                                alias))
                        .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            }
            assertThat(f.sent).isEmpty();
            assertThat(f.checks).hasValue(0);
        }
    }

    @Test
    void customHookReceivesOnlySegmentsAndDirectionAndCanBlockOrRewrite() throws Exception {
        try (var f = new Fixture()) {
            var config = policy("custom");
            f.reply = r -> "{\"decision\":\"allow\"}";
            assertThat(f.blocked(config, INPUT, KEY, "A", "B")).isFalse();
            var call = f.sent.getFirst();
            assertThat(call.uri()).isEqualTo("/v1/review");
            assertThat(call.auth()).isEqualTo("Bearer " + KEY);
            assertThat(call.json().propertyNames()).containsExactlyInAnyOrder("direction", "segments");
            assertThat(call.json().path("direction").asText()).isEqualTo("input");
            assertThat(call.json().at("/segments/1").asText()).isEqualTo("B");
            f.reply = r -> "{\"decision\":\"block\"}";
            assertThat(f.blocked(config, OUTPUT, KEY, "No")).isTrue();
            assertThat(f.sent.getLast().json().path("direction").asText()).isEqualTo("output");
            f.reply = r -> "{\"decision\":\"rewrite\",\"segments\":[\"visible\",\"safe\"]}";
            var body = prompt("visible", "hidden");
            assertThat(f.input(config.put("action", "redact"), KEY, body)).isTrue();
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("visible");
            assertThat(body.at("/messages/1/content").asText()).isEqualTo("safe");
            assertThat(body.toString()).doesNotContain("hidden");
            f.reply = r -> "{\"decision\":\"rewrite\",\"segments\":[\"wrong count\"]}";
            assertThatThrownBy(() -> f.input(config, KEY, prompt("a", "b")))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, fail -> assertThat(fail.status)
                            .isEqualTo(422));
            for (String reply : List.of(
                    "{}",
                    "{\"decision\":\"allow\",\"error\":{}}",
                    "{\"decision\":\"allow\",\"decision\":\"block\"}",
                    "{\"decision\":null}",
                    "{\"decision\":\"maybe\"}")) f.unavailable(config, KEY, reply);
        }
    }

    @Test
    void productionTargetPolicyRejectsAPrivateCustomServiceBeforeAuthorizingAnyRequest() throws Exception {
        try (var f = new Fixture()) {
            var inspector = new LlmExternalChatInspector(f.transport, new UpstreamTargetPolicy(Set.of(), false));
            var policy = Config.parse(policy("custom")
                    .put(
                            "endpoint",
                            "https://127.0.0.1:" + f.server.getAddress().getPort() + "/v1/review")
                    .put("fail_open", true));
            assertThatThrownBy(() -> inspector.inspect(
                            INPUT,
                            policy,
                            KEY,
                            List.of("private"),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            f.checks::incrementAndGet))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class)
                    .hasNoCause();
            assertThat(f.checks).hasValue(0);
            assertThat(f.sent).isEmpty();
        }
    }

    @Test
    void customServiceMayDelegateAnEmbeddingWithOnlyItsOwnCredential() throws Exception {
        try (var gatewayHook = new Fixture();
                var embedding = new Fixture();
                var http = java.net.http.HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(1))
                        .build()) {
            var endpoint = URI.create(
                    "http://127.0.0.1:" + embedding.server.getAddress().getPort() + "/v1/embeddings");
            embedding.reply = request -> "{\"data\":[{\"embedding\":[1,0],\"index\":0}]}";
            gatewayHook.reply = request -> {
                var body = OpenAiChatJson.JSON.createObjectNode().put("model", "screening-only");
                body.set("input", request.json().get("segments"));
                var call = java.net.http.HttpRequest.newBuilder(endpoint)
                        .header("Authorization", "Bearer embedding-only")
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(1))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
                try {
                    var response = http.send(call, java.net.http.HttpResponse.BodyHandlers.ofString());
                    var vector = OpenAiChatJson.JSON.readTree(response.body()).at("/data/0/embedding");
                    return response.statusCode() == 200
                                    && vector.isArray()
                                    && vector.get(0).asInt() == 1
                            ? "{\"decision\":\"block\"}"
                            : "{\"decision\":\"allow\"}";
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                } catch (IOException ex) {
                    throw new AssertionError(ex);
                }
            };
            var policy = policy("custom").put("fail_open", false);
            gatewayHook.refused(policy, KEY, "sensitive");
            assertThat(gatewayHook.sent).hasSize(1);
            assertThat(gatewayHook.sent.getFirst().auth()).isEqualTo("Bearer " + KEY);
            assertThat(gatewayHook.sent.getFirst().body()).doesNotContain("embedding-only", KEY);
            var downstream = embedding.sent.getFirst();
            assertThat(downstream.auth()).isEqualTo("Bearer embedding-only");
            assertThat(downstream.uri()).isEqualTo("/v1/embeddings");
            assertThat(downstream.json().propertyNames()).containsExactlyInAnyOrder("input", "model");
            assertThat(downstream.json().at("/input/0").asText()).isEqualTo("sensitive");
            assertThat(downstream.body()).doesNotContain(KEY, "embedding-only");
            assertThatThrownBy(() -> gatewayHook.inspector.inspect(
                            INPUT,
                            Config.parse(policy),
                            KEY,
                            List.of("revoked"),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            () -> {
                                throw new LlmCallerAccess.Denied();
                            }))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThat(gatewayHook.sent).hasSize(1);
            assertThat(embedding.sent).hasSize(1);
        }
    }

    @Test
    void failOpenCannotEraseAnExplicitBlockWhenOtherFieldsAreMalformedOrMissing() throws Exception {
        try (var f = new Fixture()) {
            for (var fixture : List.of(
                    Map.entry(AZURE, "{\"userPromptAnalysis\":{\"attackDetected\":true},\"documentsAnalysis\":{}}"),
                    Map.entry(AZURE, "{\"documentsAnalysis\":[{}, {\"attackDetected\":true}]}"),
                    Map.entry(TEXT, "{\"categoriesAnalysis\":[{\"category\":\"Hate\",\"severity\":2}]}"),
                    Map.entry(TEXT, "{\"categoriesAnalysis\":[{}, {\"category\":\"Violence\",\"severity\":7}]}"),
                    Map.entry("custom", "{\"decision\":\"block\",\"error\":\"upstream\"}"))) {
                f.reply = r -> fixture.getValue();
                assertThatThrownBy(() -> f.input(policy(fixture.getKey()), KEY, prompt("sample")))
                        .as(fixture.getKey())
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> assertThat(e.status)
                                .isEqualTo(422));
            }
            f.reply = r -> "{}";
            assertThat(f.input(policy(TEXT), KEY, prompt("sample"))).isTrue();
        }
    }

    @Test
    void customRewriteMustStillSatisfyTheLocalInputPolicy() throws Exception {
        try (var f = new Fixture()) {
            var local = LlmChatGuardrails.Policy.parse(
                    OpenAiChatJson.JSON.readTree(
                            """
                {"mode":"enforce","rules":[{"direction":"input","action":"block","literal":"forbidden"}]}
                """));
            var config = Config.parse(policy("custom").put("action", "redact"));
            f.reply = r -> "{\"decision\":\"rewrite\",\"segments\":[\"forbidden\"]}";
            assertThatThrownBy(() -> f.engine.inspectInput(
                            local,
                            config,
                            KEY,
                            prompt("allowed"),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            f.checks::incrementAndGet))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(422));
            assertThat(f.sent).hasSize(1);
        }
    }

    @Test
    void acceptsOnlyUnambiguousBedrockAnonymizationWithoutOtherInterventions() throws Exception {
        try (var f = new Fixture()) {
            var config = policy("bedrock").put("action", "redact");
            String anon =
                    """
                {"action":"GUARDRAIL_INTERVENED","assessments":[{"sensitiveInformationPolicy":{"piiEntities":[{"action":"ANONYMIZED"}]}}],
                 "outputs":[{"text":"masked"}]}
                """;
            f.reply = r -> anon;
            var body = prompt("private");
            assertThat(f.input(config, SIGNING, body)).isTrue();
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("masked");
            for (var invalid : List.of(
                    anon.replace("ANONYMIZED", "BLOCKED"),
                    anon.replace("piiEntities", "policy"),
                    anon.replace(
                            "\"sensitiveInformationPolicy\"", "\"contentPolicy\":{},\"sensitiveInformationPolicy\""),
                    anon.replace("[{\"action\":\"ANONYMIZED\"}]", "{}"),
                    anon.replace("masked", "private"),
                    anon.replace("masked", ""),
                    anon.replace("\"text\":\"masked\"", "\"text\":null"),
                    anon.replace("\"outputs\"", "\"error\":{},\"outputs\""),
                    anon.replace("\"outputs\"", "\"reply\""),
                    "{\"action\":\"GUARDRAIL_INTERVENED\",\"assessments\":[{}]}",
                    "{\"action\":\"GUARDRAIL_INTERVENED\",\"assessments\":[null]}",
                    "{\"action\":\"GUARDRAIL_INTERVENED\",\"assessments\":[]}")) {
                f.reply = r -> invalid;
                f.refused(config, KEY, "private");
            }
            f.unavailable(config, KEY, "{\"action\":\"NONE\",\"error\":true}");
        }
    }

    @Test
    void aliMaskIsAcceptedOnlyForASingleAlignedFindingWithConsistentReplacements() throws Exception {
        try (var f = new Fixture()) {
            var config = policy(ALI_AI).put("action", "redact");
            String result = "{\"Ext\":{\"Desensitization\":\"masked\"}}";
            String response =
                    """
                 {"Code":200,"Data":{"Suggestion":"mask","Detail":[{"Type":"sensitiveData","Suggestion":"mask","Result":[%s]}]}}
                 """;
            f.reply = r -> response.formatted(result + "," + result);
            var body = prompt("secret");
            assertThat(f.input(config, SIGNING, body)).isTrue();
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("masked");
            f.refused(config, SIGNING, "a", "b");
            f.refused(config, SIGNING, "a".repeat(2001));
            for (var invalid : List.of(
                    response.formatted(result).replace("sensitiveData", "other"),
                    response.formatted(result).replace("\"mask\",\"Result\"", "\"block\",\"Result\""),
                    response.formatted("{}"),
                    response.formatted(""),
                    response.formatted(result + "," + result.replace("masked", "other")),
                    response.formatted(result).replace("\"Data\"", "\"error\":{},\"Data\""))) {
                f.reply = r -> invalid;
                f.refused(config, SIGNING, "secret");
            }
            var text = policy(ALI_TEXT).put("risk_level_threshold", "low");
            f.reply = r -> "{\"Code\":200,\"Data\":{\"RiskLevel\":\"low\"}}";
            f.refused(text, SIGNING, "secret");
            f.unavailable(config, SIGNING, "{\"Code\":200,\"Data\":null}");
            f.unavailable(config, SIGNING, "{\"Code\":99999999999,\"Data\":{}}");
            f.unavailable(config, SIGNING, "{\"Code\":200,\"Data\":{\"Suggestion\":\"pass\"},\"error\":true}");
            f.unavailable(text, SIGNING, "{\"Code\":200,\"Data\":{\"RiskLevel\":\"none\"},\"error\":true}");
        }
    }

    @Test
    void transportErrorsRespectDirectionAuthorizationAndDeadlineWithoutReflectingText() throws Exception {
        try (var f = new Fixture()) {
            var config = policy("custom").put("action", "redact");
            f.unavailable(config, KEY, "[]");
            f.unavailable(config, KEY, "{\"decision\":\"allow\",\"unrecognized\":0}");
            f.reply = r -> "{\"decision\":\"rewrite\",\"segments\":[\"redacted\"],\"unknown\":true}";
            f.refused(config, KEY, "private");
            var azure = policy(AZURE);
            f.unavailable(azure, KEY, "{\"userPromptAnalysis\":{\"attackDetected\":null}}");
            f.unavailable(azure, KEY, ALLOW.replace("[]", "{}"));
            f.unavailable(azure, KEY, ALLOW.replace("[]", "[{\"attackDetected\":false}],\"error\":{}"));
            f.reply = r -> ALLOW.replace(",\"documentsAnalysis\":[]", "");
            assertThat(f.blocked(azure, INPUT, KEY, "approved")).isFalse();
            var moderation = policy(TEXT);
            f.unavailable(moderation, KEY, "{\"categoriesAnalysis\":[],\"blocklistsMatch\":[]}");
            f.unavailable(moderation, KEY, "{\"categoriesAnalysis\":[{\"category\":\"Hate\",\"severity\":0}]}");
            f.sent.clear();
            assertThat(f.inspector.inspect(
                            INPUT,
                            Config.parse(config),
                            KEY,
                            List.of(),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            f.checks::incrementAndGet))
                    .isEmpty();
            assertThatThrownBy(() -> new LlmExternalChatInspector(
                            f.transport,
                            new UpstreamTargetPolicy(Set.of(), false),
                            null,
                            null,
                            URI.create("http://example.com:80")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.inspector.inspect(
                            INPUT,
                            Config.parse(config),
                            KEY,
                            List.of("private"),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            () -> {
                                throw new LlmCallerAccess.Denied();
                            }))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThatThrownBy(() -> f.inspector.inspect(
                            INPUT,
                            Config.parse(config),
                            KEY,
                            List.of("private"),
                            System.nanoTime() - 1,
                            RequestAbortSignal.NONE,
                            f.checks::incrementAndGet))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            assertThat(f.sent).isEmpty();
        }
    }

    private static ObjectNode lakera() {
        return OpenAiChatJson.JSON
                .createObjectNode()
                .put("backend", "lakera")
                .put("project_id", "project-Test")
                .put("direction", "both")
                .put("action", "redact")
                .put("mask_pii", true)
                .put("mode", "enforce")
                .put("timeout_ms", 1500)
                .put("fail_open", true)
                .put("output_fail_open", false);
    }

    @Test
    void lakeraUsesAnOptInHttpsBaseAndBindsTheCredentialToBothProjectAndOrigin() throws Exception {
        var original = Config.parse(lakera());
        var custom = lakera().put("lakera_base_url", "https://inspection.example.org/tenant-a/");
        var config = Config.parse(custom);
        assertThat(config.endpoint()).isEqualTo("https://inspection.example.org/tenant-a/v2/guard");
        assertThat(config.usesOperatorEndpoint()).isTrue();
        assertThat(config.credentialScope()).isNotEqualTo(original.credentialScope());
        assertThat(config.toJson().path("lakera_base_url").asText())
                .isEqualTo("https://inspection.example.org/tenant-a");
        assertThat(Config.parse(config.toJson())).isEqualTo(config);
        assertThat(Config.parse(custom.deepCopy().put("project_id", "project-New"))
                        .credentialScope())
                .isNotEqualTo(config.credentialScope());
        var moved = custom.deepCopy().put("lakera_base_url", "https://inspection.example.org/other");
        assertThat(Config.parse(moved).credentialScope()).isNotEqualTo(config.credentialScope());
        assertThat(Config.parse(lakera().put("lakera_base_url", "https://api.lakera.ai/")))
                .isEqualTo(original);
        try (var f = new Fixture()) {
            f.reply = request -> "{\"flagged\":false}";
            assertThat(f.blocked(custom, OUTPUT, KEY, "reply")).isFalse();
            var sent = f.sent.getFirst();
            assertThat(sent.uri()).isEqualTo("/tenant-a/v2/guard");
            assertThat(sent.auth()).isEqualTo("Bearer " + KEY);
            assertThat(sent.json().path("project_id").asText()).isEqualTo("project-Test");
            assertThat(sent.body()).doesNotContain(KEY, "inspection.example.org");
            f.reply = request -> "{\"flagged\":true}";
            f.refused(moved, KEY, "deny");
            assertThat(f.sent.getLast().uri()).isEqualTo("/other/v2/guard");
            assertThat(f.sent).hasSize(2);
        }
    }

    @Test
    void rejectsMalformedLakeraBasesWithoutLeakingTheOperatorValue() {
        var v = Config.parse(lakera());
        for (var endpoint : java.util.Arrays.asList(
                null,
                "https://checks.example.org/wrong",
                "https://checks.example.org//v2/guard",
                "https://checks.example.org/" + "a".repeat(2040) + "/v2/guard")) {
            assertThatThrownBy(() -> new Config(
                            endpoint,
                            v.direction(),
                            v.mode(),
                            v.action(),
                            v.language(),
                            v.entities(),
                            v.timeoutMs(),
                            v.inputMessages(),
                            v.backend(),
                            v.failOpen(),
                            v.outputFailOpen(),
                            v.projectId(),
                            v.service()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(Config.parse(lakera().put("lakera_base_url", "https://inspection.example.org/tenant-a"))
                        .toJson()
                        .has("lakera_base_url"))
                .isTrue();
        for (String invalid : List.of(
                "",
                "http://checks.example.org",
                "https://bad:secret@checks.example.org",
                "https://checks.example.org:0",
                "https://checks.example.org:99999",
                "https://checks.example.org/../x",
                "https://checks.example.org/..",
                "https://checks.example.org/a/./b",
                "https://checks.example.org/x//y",
                "https://checks.example.org/%2e",
                "https://checks.example.org/#id",
                "https://checks.example.org?value=secret")) {
            assertThatThrownBy(() -> Config.parse(lakera().put("lakera_base_url", invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("secret")
                    .hasMessageNotContaining("checks.example.org");
        }
        assertThatThrownBy(() -> Config.parse(lakera().putNull("lakera_base_url")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Config.parse(lakera().put("lakera_base_url", 42)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lakeraRedactionOnlyReplacesAttributedCodePointRangesInTheSelectedMessages() throws Exception {
        try (var f = new Fixture()) {
            var policy = lakera();
            assertThat(Config.parse(policy).toJson()).isEqualTo(policy);
            f.reply = r ->
                    """
               {"flagged":true,"breakdown":[{"detector_type":"pii/email","detected":true},{"detector_type":"other","detected":false}],
                "payload":[{"message_id":1,"start":2,"end":5,"detector_type":"pii/email"},
                           {"message_id":1,"start":0,"end":1,"detector_type":"pii/email"}]}
               """;
            var body = prompt("keep", "😀-abc好");
            assertThat(f.input(policy, KEY, body)).isTrue();
            assertThat(f.sent).hasSize(1);
            var request = f.sent.getFirst().json();
            assertThat(request.path("project_id").asText()).isEqualTo("project-Test");
            assertThat(request.path("payload").asBoolean()).isTrue();
            assertThat(request.path("breakdown").asBoolean()).isTrue();
            assertThat(request.path("messages"))
                    .isEqualTo(prompt("keep", "😀-abc好").path("messages"));
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("keep");
            assertThat(body.at("/messages/1/content").asText()).isEqualTo("[MASKED EMAIL]-[MASKED EMAIL]好");
            f.reply = r -> "{\"flagged\":false}";
            assertThat(f.blocked(policy, OUTPUT, KEY, "reply")).isFalse();
            assertThat(f.sent.getLast().json().at("/messages/0/role").asText()).isEqualTo("assistant");
            assertThatThrownBy(() -> Config.parse(lakera().put("mask_pii", "true")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> Config.parse(lakera().put("action", "block")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> Config.parse(lakera().put("mask_pii", false)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void anIncompleteMixedOrAmbiguousLakeraMaskIsAlwaysABlockEvenOnFailOpen() throws Exception {
        String detection = "{\"detector_type\":\"pii/email\",\"detected\":true}";
        String span = "{\"message_id\":0,\"start\":0,\"end\":2,\"detector_type\":\"pii/email\"}";
        String reply = "{\"flagged\":true,\"breakdown\":[%s],\"payload\":[%s]}";
        try (var f = new Fixture()) {
            var config = lakera();
            for (String bad : List.of(
                    "{\"flagged\":true}",
                    reply.formatted("", span),
                    reply.formatted(detection, ""),
                    reply.formatted(detection.replace("true", "1"), span),
                    reply.formatted(detection.replace("true", "false"), span),
                    reply.formatted(detection.replace("pii/email", "injection"), span),
                    reply.formatted(detection + "," + detection.replace("email", "phone"), span),
                    reply.formatted(detection, span.replace("email", "phone")),
                    reply.formatted(detection, span.replace("\"end\":2", "\"end\":4")),
                    reply.formatted(detection, span.replace("\"end\":2", "\"end\":0")),
                    reply.formatted(detection, span.replace("\"start\":0", "\"start\":-1")),
                    reply.formatted(detection, span.replace("\"message_id\":0", "\"message_id\":1")),
                    reply.formatted(detection, span.replace("\"message_id\":0", "\"message_id\":\"0\"")),
                    reply.formatted(detection, span + "," + span),
                    reply.formatted(detection, span).replace("\"flagged\":true", "\"flagged\":true,\"error\":{}"))) {
                f.reply = r -> bad;
                f.refused(config, KEY, "abc");
            }
        }
    }

    @Test
    void abortWhileTheAuthorizedScreeningServiceIsRunningCannotFailOpenOrReachAnotherChunk() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var disconnected = new CompletableFuture<Void>();
        var abort = new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return disconnected.isDone();
            }

            @Override
            public CompletableFuture<Void> whenAborted() {
                return disconnected;
            }
        };
        try (var f = new Fixture()) {
            f.reply = r -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return ALLOW;
            };
            var config = Config.parse(policy(AZURE).put("timeout_ms", 5000));
            var call = new FutureTask<>(() -> f.engine.inspectInput(
                    null,
                    config,
                    KEY,
                    prompt("a".repeat(11200)),
                    Fixture.deadline(),
                    abort,
                    f.checks::incrementAndGet));
            Thread.startVirtualThread(call);
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                disconnected.complete(null);
                assertThatThrownBy(() -> call.get(1, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(OpenAiApi.Failure.class)
                        .cause()
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> assertThat(e.status)
                                .isEqualTo(503));
                assertThat(f.sent).hasSize(1);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void customTimeoutCanOnlyBypassAnAuthorizedRemoteFailureWhenRequested() throws Exception {
        var release = new CountDownLatch(1);
        try (var f = new Fixture()) {
            f.reply = r -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "{\"decision\":\"allow\"}";
            };
            try {
                var config = policy("custom").put("timeout_ms", 500);
                assertThat(f.input(config, KEY, prompt("private"))).isTrue();
                assertThat(f.sent).hasSize(1);
                assertThatThrownBy(() -> f.input(config.put("fail_open", false), KEY, prompt("private")))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> assertThat(e.status)
                                .isEqualTo(503))
                        .hasMessageNotContaining("private")
                        .hasMessageNotContaining(KEY);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void ambiguousMaskContainersCannotBeTreatedAsAuthorizedReplacementText() throws Exception {
        try (var f = new Fixture()) {
            var config = policy(ALI_AI).put("action", "redact");
            f.reply = r ->
                    """
               {"Code":200,"Data":{"Suggestion":"mask","Detail":[{"Type":"sensitiveData","Suggestion":"mask",
                     "Result":{"item":{"Ext":{"Desensitization":"injected"}}}}]}}
               """;
            f.refused(config, SIGNING, "secret");
        }
    }

    static ObjectNode prompt(String... texts) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = node.putArray("messages");
        for (String value : texts) messages.addObject().put("role", "user").put("content", value);
        return node;
    }

    record Sent(String uri, String auth, String key, String type, String body) {
        JsonNode json() {
            return OpenAiChatJson.JSON.readTree(body);
        }

        Map<String, String> form() {
            return Arrays.stream(body.split("&"))
                    .map(s -> s.split("=", 2))
                    .collect(Collectors.toMap(x -> x[0], x -> URLDecoder.decode(x[1], StandardCharsets.UTF_8)));
        }

        JsonNode params() {
            return OpenAiChatJson.JSON.readTree(form().get("ServiceParameters"));
        }
    }

    static class Fixture implements AutoCloseable {
        final HttpServer server;
        final ApacheLlmTransport transport = new ApacheLlmTransport(2, Duration.ofSeconds(2));
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        final AtomicInteger checks = new AtomicInteger();
        volatile Function<Sent, String> reply;
        final LlmExternalChatInspector inspector;
        final LlmChatGuardrails engine;

        Fixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    var request = new Sent(
                            exchange.getRequestURI().toString(),
                            headers.getFirst("Authorization"),
                            headers.getFirst("Ocp-Apim-Subscription-Key"),
                            headers.getFirst("Content-Type"),
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    sent.add(request);
                    var content = reply.apply(request).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, content.length);
                    exchange.getResponseBody().write(content);
                }
            });
            server.start();
            var origin = "http://127.0.0.1:" + server.getAddress().getPort();
            inspector = new LlmExternalChatInspector(
                    transport,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    URI.create(origin + "/v1/moderations"),
                    URI.create(origin + "/v2/guard"),
                    URI.create(origin));
            engine = new LlmChatGuardrails(inspector);
        }

        boolean blocked(ObjectNode json, LlmChatGuardrails.Direction direction, String key, String... texts) {
            var verdicts = inspector.inspect(
                    direction,
                    Config.parse(json),
                    key,
                    List.of(texts),
                    deadline(),
                    RequestAbortSignal.NONE,
                    checks::incrementAndGet);
            assertThat(verdicts).hasSize(texts.length);
            return verdicts.stream().anyMatch(s -> !s.isEmpty());
        }

        boolean input(ObjectNode json, String key, ObjectNode body) {
            return engine.inspectInput(
                    null, Config.parse(json), key, body, deadline(), RequestAbortSignal.NONE, checks::incrementAndGet);
        }

        void refused(ObjectNode json, String key, String... values) {
            assertThatThrownBy(() -> input(json, key, prompt(values)))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(422));
        }

        void unavailable(ObjectNode json, String key, String response) {
            reply = r -> response;
            assertThatThrownBy(() -> blocked(json, OUTPUT, key, "abc"))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class)
                    .hasNoCause();
        }

        static long deadline() {
            return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        }

        @Override
        public void close() {
            server.stop(0);
            transport.close();
        }
    }
}
