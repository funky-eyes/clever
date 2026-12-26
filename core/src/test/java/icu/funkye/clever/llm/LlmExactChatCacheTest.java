package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.llm.LlmRegistry.RoutingStrategy.FAILOVER;
import static icu.funkye.clever.llm.LlmRegistry.RoutingStrategy.LEAST_BUSY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmExactChatCacheTest {
    private static final String REQUEST =
            """
            {"model":"gpt","messages":[{"role":"system","content":"brief"},{"role":"user","content":"hello"}],
              "temperature":0.5,"stop":["STOP","END"],"max_tokens":100}
            """;
    private static final String RESPONSE =
            """
            {"object":"chat.completion","model":"gpt","id":"provider-id","created":10,
              "choices":[{"index":0,"message":{"role":"assistant","content":"こんにちは"},"finish_reason":"stop"}],
              "usage":{"total_tokens":17,"completion_tokens":4,"prompt_tokens":13,
                "prompt_tokens_details":{"cached_tokens":7,"cache_write_tokens":0}}}
            """;
    private static final LlmRegistry.Route PRIMARY = route("team", "primary", 1, 2, 0, FAILOVER);
    private static final LlmRegistry.Route BACKUP = route("team", "backup", 1, 3, 1, FAILOVER);

    @Test
    void extendedTextIsOptInAndNeverExpandsTeamOrJsonObjectReuse() {
        assertThat(LlmExactChatCache.exactExtendedText(null)).isFalse();
        assertThat(LlmExactChatCache.exactExtendedText("  ")).isFalse();
        assertThat(LlmExactChatCache.exactExtendedText(" false ")).isFalse();
        assertThat(LlmExactChatCache.exactExtendedText(" TRue ")).isTrue();
        assertThatThrownBy(() -> LlmExactChatCache.exactExtendedText("yes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT");
        var cache = new LlmExactChatCache(null, true);
        var policy = new LlmRegistry.ChatPolicy(9, null, 60);
        var routes = List.of(PRIMARY, BACKUP);
        var extended = cache.requestKey(request(REQUEST), "caller-a", routes, policy, false, false);
        assertThat(extended.extendedText()).isTrue();
        assertThat(extended.digest())
                .isNotEqualTo(key(REQUEST, "caller-a", policy).digest())
                .isNotEqualTo(cache.requestKey(request(REQUEST), "caller-b", routes, policy, false, false)
                        .digest());
        assertThat(new LlmExactChatCache().requestKey(request(REQUEST), "caller-a", routes, policy, false, false))
                .isEqualTo(key(REQUEST, "caller-a", policy));
        var shared = new LlmRegistry.ChatPolicy(
                9,
                null,
                60,
                null,
                null,
                null,
                null,
                null,
                null,
                LlmRegistry.CacheBackend.AUTO,
                LlmRegistry.CacheScope.TEAM);
        assertThat(cache.requestKey(request(REQUEST), "caller-a", routes, shared, false, false))
                .isEqualTo(key(REQUEST, "caller-a", shared));
        var json = request(REQUEST);
        json.putObject("response_format").put("type", "json_object");
        var structured = cache.requestKey(json, "caller-a", routes, policy, false, true);
        assertThat(structured.jsonObject()).isTrue();
        assertThat(structured.extendedText()).isFalse();
        assertThat(cache.requestKey(json, "caller-a", routes, policy, false, false))
                .isNull();
    }

    @Test
    void extendedTextPreservesTheExactFinishAndRefusalButNeverIndexesThemForSimilarity() {
        var policy = new LlmRegistry.ChatPolicy(3, null, 60);
        var ordinary = key(REQUEST, "caller-a", policy);
        var cache = new LlmExactChatCache(null, true);
        var key = cache.requestKey(request(REQUEST), "caller-a", List.of(PRIMARY, BACKUP), policy, false, false);
        var query = new LlmSemanticChatCache.Query(
                new LlmSemanticChatCache.Namespace(
                        ordinary, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                "hello");
        var embedding = new LlmSemanticProbe.Result(
                query,
                LlmSemanticChatCache.vector(
                        GatewayResponse.json(
                                200,
                                "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[1,0]}]}")));
        for (String text : List.of(
                RESPONSE.replace("こんにちは", ""),
                RESPONSE.replace("\"stop\"", "\"length\""),
                RESPONSE.replace("\"こんにちは\"", "null,\"refusal\":\"declined\""))) {
            assertThat(cache.put(
                            key, GatewayResponse.json(200, RESPONSE), 60, LlmRegistry.CacheBackend.MEMORY, embedding))
                    .isTrue();
            assertThat(cache.readSimilar(embedding, 1.0)).isNotNull();
            assertThat(cache.put(ordinary, GatewayResponse.json(200, text), 60)).isFalse();
            assertThat(cache.put(key, GatewayResponse.json(200, text), 60, LlmRegistry.CacheBackend.MEMORY, embedding))
                    .isTrue();
            assertThat(cache.readSimilar(embedding, 1.0)).isNull();
            var reply = OpenAiChatJson.object(cache.get(key).body());
            assertThat(reply.path("choices")).isEqualTo(request(text).path("choices"));
            assertThat(reply.path("id").asText()).isNotEqualTo("provider-id");
            assertThat(cache.get(ordinary)).isNull();
        }
    }

    @Test
    void extendedTextRejectsMalformedOrAmbiguousOutputAndKeepsThePreviousEntry() {
        var cache = new LlmExactChatCache(null, true);
        var key = cache.requestKey(
                request(REQUEST), "caller-a", List.of(PRIMARY), new LlmRegistry.ChatPolicy(1, null, 60), false, false);
        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 60)).isTrue();
        for (var value : List.of(
                RESPONSE.replace("こんにちは", "  "),
                RESPONSE.replace("こんにちは", "\\ud800"),
                RESPONSE.replace("\"こんにちは\"", "null"),
                RESPONSE.replace("\"こんにちは\"", "null,\"refusal\":\"\""),
                RESPONSE.replace("\"こんにちは\"", "null,\"refusal\":\"\\ud800\""),
                RESPONSE.replace("\"こんにちは\"", "null,\"refusal\":false"),
                RESPONSE.replace("\"こんにちは\"", "\"note\",\"refusal\":\"denied\""),
                RESPONSE.replace("\"こんにちは\"", "null,\"refusal\":\"denied\"").replace("\"stop\"", "\"length\""),
                RESPONSE.replace("\"こんにちは\"", "\"note\",\"tool_calls\":[]"),
                RESPONSE.replace("\"stop\"", "\"content_filter\""),
                RESPONSE.replace("\"stop\"", "\"tool_calls\""),
                RESPONSE.replace("\"stop\"", "\"length\"").replace("こんにちは", ""),
                RESPONSE.replace("\"stop\"", "\"length\"").replace("\"total_tokens\":17", "\"total_tokens\":18"))) {
            assertThat(cache.put(key, GatewayResponse.json(200, value), 60))
                    .as(value)
                    .isFalse();
        }
        assertThat(replayContent(cache.get(key))).isEqualTo("こんにちは");
    }

    @Test
    void supportsSevenDayCacheTtlAndExpiresAtTheBoundary() {
        assertThat(new LlmRegistry.ChatPolicy(0, null, 3601).cacheTtlSeconds()).isEqualTo(3601);
        assertThat(new LlmRegistry.ChatPolicy(0, null, 604800).cacheTtlSeconds())
                .isEqualTo(604800);
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(0, null, 604801))
                .isInstanceOf(IllegalArgumentException.class);
        var now = new AtomicLong(0);
        var cache = new LlmExactChatCache(2, 8192, now::get);
        var key = key(REQUEST);
        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 604800)).isTrue();
        now.addAndGet(TimeUnit.SECONDS.toNanos(604799));
        assertThat(cache.get(key)).isNotNull();
        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertThat(cache.get(key)).isNull();
        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 604801)).isFalse();
    }

    @Test
    void canonicalKeyRetainsOrderedContentAndOutputOptions() {
        var equivalent =
                """
            { "stop": ["STOP", "END"], "temperature": 0.5, "messages": [
                { "content": "brief", "role": "system" }, { "content": "hello", "role": "user" }],
                "max_tokens": 100, "model": "gpt" }
            """;
        assertThat(key(equivalent)).isEqualTo(key(REQUEST));
        assertThat(key(REQUEST).digest()).matches("[0-9a-f]{64}");

        assertThat(key(REQUEST.replace("[\"STOP\",\"END\"]", "[\"END\",\"STOP\"]")))
                .isNotEqualTo(key(REQUEST));
        assertThat(key(REQUEST.replace("brief", "long"))).isNotEqualTo(key(REQUEST));
        assertThat(key(REQUEST.replace("\"max_tokens\":100", "\"max_tokens\":101")))
                .isNotEqualTo(key(REQUEST));
        assertThat(key(REQUEST.replace("\"max_tokens\":100", "\"max_completion_tokens\":100")))
                .isNotEqualTo(key(REQUEST));
        assertThat(key(REQUEST.replace("\"temperature\":0.5", "\"temperature\":0.6")))
                .isNotEqualTo(key(REQUEST));
    }

    @Test
    void fencesCallerTeamPolicyAndAllConfiguredTargetRevisions() {
        var routes = List.of(PRIMARY, BACKUP);
        var original = LlmExactChatCache.key(request(REQUEST), "caller-a", routes, 9);
        assertThat(original).isNotNull();
        assertThat(LlmExactChatCache.key(request(REQUEST), "caller-b", routes, 9))
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(request(REQUEST), "caller-a", routes, 10))
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(
                        request(REQUEST), "caller-a", List.of(route("other", "primary", 1, 2, 0, FAILOVER), BACKUP), 9))
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(
                        request(REQUEST), "caller-a", List.of(route("team", "primary", 2, 2, 0, FAILOVER), BACKUP), 9))
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(
                        request(REQUEST), "caller-a", List.of(PRIMARY, route("team", "backup", 1, 4, 1, FAILOVER)), 9))
                .isNotEqualTo(original);
        // A provider credential rotation changes only the primary's provider version and must fence the key.
        assertThat(LlmExactChatCache.key(
                        request(REQUEST), "caller-a", List.of(route("team", "primary", 1, 3, 0, FAILOVER), BACKUP), 9))
                .isNotNull()
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(PRIMARY), 9))
                .isNotEqualTo(original);
        assertThat(LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(BACKUP, PRIMARY), 9))
                .isNotEqualTo(original);
    }

    @Test
    void teamScopeSharesOnlyWithinTeamAndStaysDisjointFromCallerScope() {
        var semantic = new LlmSemanticChatCache.Settings("embed", 0.95);
        var caller = new LlmRegistry.ChatPolicy(9, null, 60, null, null, semantic);
        var team = new LlmRegistry.ChatPolicy(
                9,
                null,
                60,
                null,
                null,
                semantic,
                null,
                null,
                null,
                LlmRegistry.CacheBackend.AUTO,
                LlmRegistry.CacheScope.TEAM);
        assertThat(key(REQUEST, "caller-a", caller)).isNotEqualTo(key(REQUEST, "caller-b", caller));
        assertThat(key(REQUEST, "caller-a", team)).isEqualTo(key(REQUEST, "caller-b", team));
        assertThat(key(REQUEST, "caller-a", team)).isNotEqualTo(key(REQUEST, "caller-a", caller));
        assertThat(key(REQUEST, "caller-a", team).digest()).matches("[0-9a-f]{64}");
        assertThat(key(REQUEST, null, team)).isNull();
        assertThat(key(REQUEST, "{\"cache_scope\":\"team\"}", team)).isEqualTo(key(REQUEST, "caller-a", team));
        assertThat(key(REQUEST, "{\"cache_scope\":\"team\"}", team))
                .isNotEqualTo(key(REQUEST, "{\"cache_scope\":\"team\"}", caller));
        var otherTeam = route("other-team", "primary", 1, 2, 0, FAILOVER);
        assertThat(LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(otherTeam), team))
                .isNotEqualTo(LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(PRIMARY), team));
        var teamRevision = new LlmRegistry.ChatPolicy(
                10,
                null,
                60,
                null,
                null,
                semantic,
                null,
                null,
                null,
                LlmRegistry.CacheBackend.AUTO,
                LlmRegistry.CacheScope.TEAM);
        assertThat(key(REQUEST, "caller-a", teamRevision)).isNotEqualTo(key(REQUEST, "caller-a", team));
        assertThatThrownBy(() -> LlmRegistry.CacheScope.fromWireName("tenant"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void textBlockPartitioningProducesDistinctCacheKeys() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        String original = blocks("A", "B");
        String reversed = blocks("B", "A");
        String singleBlock = blocks("AB");
        String stringContent =
                "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"AB\"}],\"max_tokens\":100}";

        var originalKey = exactKey(original, "caller-a", policy);
        assertThat(originalKey).isNotNull();
        assertThat(originalKey.digest()).matches("[0-9a-f]{64}");

        var reversedKey = exactKey(reversed, "caller-a", policy);
        var singleBlockKey = exactKey(singleBlock, "caller-a", policy);
        var stringContentKey = exactKey(stringContent, "caller-a", policy);
        var otherCallerKey = exactKey(original, "caller-b", policy);
        assertThat(reversedKey).isNotNull();
        assertThat(singleBlockKey).isNotNull();
        assertThat(stringContentKey).isNotNull();
        assertThat(otherCallerKey).isNotNull();
        assertThat(reversedKey.digest()).isNotEqualTo(originalKey.digest());
        assertThat(singleBlockKey.digest()).isNotEqualTo(originalKey.digest());
        assertThat(stringContentKey.digest()).isNotEqualTo(originalKey.digest());
        assertThat(otherCallerKey.digest()).isNotEqualTo(originalKey.digest());
    }

    private static LlmExactChatCache.Key optedInKey(ObjectNode body) {
        return LlmExactChatCache.key(
                OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body)),
                "caller-a",
                List.of(PRIMARY, BACKUP),
                new LlmRegistry.ChatPolicy(1, null, 60),
                true,
                true);
    }

    private static void assertInvalidFormat(ObjectNode body) {
        assertThatThrownBy(() -> OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body)))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(400);
                    assertThat(failure.param).isEqualTo("response_format");
                });
    }

    @Test
    void validStrictJsonSchemaIsNotCachedWhileJsonObjectIsCached() {
        var strict = request(REQUEST);
        var definition =
                strict.putObject("response_format").put("type", "json_schema").putObject("json_schema");
        definition.put("name", "answer").put("description", "A structured answer");
        definition.putObject("schema").put("type", "object");
        definition.put("strict", true);
        assertThat(optedInKey(strict)).isNull();

        var jsonObject = request(REQUEST);
        jsonObject.putObject("response_format").put("type", "json_object");
        assertThat(optedInKey(jsonObject)).isNotNull();
    }

    @Test
    void malformedResponseFormatsFailRequestValidationBeforeAnyCacheKey() {
        var nested = request(REQUEST);
        nested.putObject("response_format").put("type", "json_object").putObject("json_schema");
        var nonBooleanStrict = request(REQUEST);
        nonBooleanStrict
                .putObject("response_format")
                .put("type", "json_schema")
                .putObject("json_schema")
                .put("name", "answer")
                .put("strict", "true")
                .putObject("schema")
                .put("type", "object");
        var oversized = request(REQUEST);
        oversized
                .putObject("response_format")
                .put("type", "json_schema")
                .putObject("json_schema")
                .put("name", "answer")
                .putObject("schema")
                .put("description", "x".repeat(70 * 1024));
        for (var body : List.of(nested, nonBooleanStrict, oversized)) assertInvalidFormat(body);
    }

    @Test
    void exactJsonObjectRequestsCacheWhenTheOptionIsOn() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        String plain =
                "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"max_tokens\":100}";
        String jsonText =
                plain.replace("\"max_tokens\":100", "\"max_tokens\":100,\"response_format\":{\"type\":\"text\"}");
        String jsonObject = plain.replace(
                "\"max_tokens\":100", "\"max_tokens\":100,\"response_format\":{\"type\":\"json_object\"}");
        String jsonSchema = plain.replace(
                "\"max_tokens\":100",
                "\"max_tokens\":100,\"response_format\":{\"type\":\"json_schema\","
                        + "\"json_schema\":{\"name\":\"answer\",\"schema\":{\"type\":\"object\"}}}");

        // json_object stays denied unless the json_object option itself is on.
        assertThat(key(jsonObject, "caller-a", policy)).isNull();
        assertThat(LlmExactChatCache.key(
                        request(jsonObject), "caller-a", List.of(PRIMARY, BACKUP), policy, true, false))
                .isNull();

        var jsonObjectKey = jsonObjectKey(jsonObject, "caller-a", policy);
        assertThat(jsonObjectKey).isNotNull();
        assertThat(jsonObjectKey.digest()).matches("[0-9a-f]{64}");
        var otherCaller = jsonObjectKey(jsonObject, "caller-b", policy);
        assertThat(otherCaller).isNotNull();
        assertThat(otherCaller.digest()).isNotEqualTo(jsonObjectKey.digest());
        assertThat(jsonObjectKey.digest())
                .isNotEqualTo(jsonObjectKey(plain, "caller-a", policy).digest());
        assertThat(jsonObjectKey.digest())
                .isNotEqualTo(jsonObjectKey(jsonText, "caller-a", policy).digest());

        assertThat(jsonObjectKey(jsonSchema, "caller-a", policy)).isNull();
        assertThat(jsonObjectKey(
                        jsonObject.replace("\"max_tokens\":100", "\"max_tokens\":100,\"stream\":true"),
                        "caller-a",
                        policy))
                .isNull();
    }

    @Test
    void jsonObjectBlocksRequireBothExactOptionsAndKeepBlockBoundaries() {
        var history = new LlmSemanticChatCache.Settings("embed", 0.95, true);
        var policy = new LlmRegistry.ChatPolicy(1, null, 60, null, null, history);
        var routes = List.of(PRIMARY, BACKUP);
        var body = request(blocks("A", "B"));
        body.putObject("response_format").put("type", "json_object");
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, policy, false, false))
                .isNull();
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, policy, false, true))
                .isNull();
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, policy, true, false))
                .isNull();
        assertThat(LlmSemanticChatCache.eligibleText(body, history)).isNull();

        var key = LlmExactChatCache.key(body, "caller-a", routes, policy, true, true);
        assertThat(key).isNotNull();
        assertThat(key.jsonObject()).isTrue();
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, policy, true, true))
                .isEqualTo(key);
        for (String candidate : List.of(blocks("AB"), blocks("B", "A"), blocks("x".repeat(1024)))) {
            var other = request(candidate);
            other.set("response_format", body.get("response_format"));
            assertThat(LlmExactChatCache.key(other, "caller-a", routes, policy, true, true))
                    .isNotNull()
                    .isNotEqualTo(key);
        }
        for (String candidate :
                List.of(blocks(" "), blocks("x".repeat(1025)), blocks("A").replace("\"text\":\"A\"", "\"text\":1"))) {
            var invalid = request(candidate);
            invalid.set("response_format", body.get("response_format"));
            assertThat(LlmExactChatCache.key(invalid, "caller-a", routes, policy, true, true))
                    .isNull();
        }
        String mediaBlocks = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"A\"},"
                + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://example.invalid/a.png\"}}]}],"
                + "\"max_tokens\":100,\"response_format\":{\"type\":\"json_object\"}}";
        assertThat(LlmExactChatCache.key(request(mediaBlocks), "caller-a", routes, policy, true, true))
                .isNull();
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, new LlmRegistry.ChatPolicy(1, null, 60), true, true))
                .isEqualTo(key);
        var plain = body.deepCopy();
        var user = (ObjectNode) plain.path("messages").get(0);
        user.put("content", "AB");
        var stringKey = LlmExactChatCache.key(plain, "caller-a", routes, policy, true, true);
        assertThat(stringKey).isNotNull().isNotEqualTo(key);
        assertThat(LlmExactChatCache.key(plain, "caller-a", routes, policy, false, true))
                .isEqualTo(stringKey);
        user.put("content", "a".repeat(1025));
        assertThat(LlmExactChatCache.key(plain, "caller-a", routes, policy, true, true))
                .isNotNull();

        var transcript = body.deepCopy();
        var assistant = transcript
                .withArray("messages")
                .addObject()
                .put("role", "assistant")
                .put("content", "ok");
        assertThat(LlmExactChatCache.key(transcript, "caller-a", routes, policy, true, true))
                .isNotNull()
                .isNotEqualTo(key);
        assistant.put("content", "a".repeat(1024));
        assertThat(LlmExactChatCache.key(transcript, "caller-a", routes, policy, true, true))
                .isNull();

        body.withObject("/response_format").put("extra", true);
        assertThat(LlmExactChatCache.key(body, "caller-a", routes, policy, true, true))
                .isNull();
    }

    @Test
    void exactJsonObjectSettingIsOffByDefaultAndAcceptsOnlyTrueOrFalse() {
        assertThat(LlmExactChatCache.exactJsonObject(null)).isFalse();
        assertThat(LlmExactChatCache.exactJsonObject("")).isFalse();
        assertThat(LlmExactChatCache.exactJsonObject("   ")).isFalse();
        assertThat(LlmExactChatCache.exactJsonObject("true")).isTrue();
        assertThat(LlmExactChatCache.exactJsonObject("TRUE")).isTrue();
        assertThat(LlmExactChatCache.exactJsonObject("True")).isTrue();
        assertThat(LlmExactChatCache.exactJsonObject(" true ")).isTrue();
        assertThat(LlmExactChatCache.exactJsonObject("false")).isFalse();
        assertThat(LlmExactChatCache.exactJsonObject("FALSE")).isFalse();
        assertThat(LlmExactChatCache.exactJsonObject("  false  ")).isFalse();
        for (String invalid : new String[] {"yes", "1", "on", "true false", "maybe", "null"}) {
            assertThatThrownBy(() -> LlmExactChatCache.exactJsonObject(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(invalid);
        }
    }

    @Test
    void jsonObjectKeyReplaysOnlyASingleJsonObjectWithExactDecimals() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        var cache = new LlmExactChatCache();
        String jsonObject = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],"
                + "\"max_tokens\":100,\"response_format\":{\"type\":\"json_object\"}}";
        var key = jsonObjectKey(jsonObject, "caller-a", policy);
        assertThat(key).isNotNull();

        String exact =
                "{\"emoji\":\"\\uD83D\\uDE03\",\"literal\":\"\\\\uD800\",\"answer\":123456789012345678901.2500,\"nested\":{\"list\":[1,2,{\"ok\":true}]},"
                        + "\"text\":\"日本語 \\\"quoted\\\" \\\\ tab\\t\"}";
        cache.put(key, completion(exact), 60);
        var hit = cache.get(key);
        assertThat(hit).isNotNull();
        var content = OpenAiChatJson.object(hit.body())
                .path("choices")
                .path(0)
                .path("message")
                .path("content");
        assertThat(content.textValue()).isEqualTo(exact);
        assertThat(OpenAiChatJson.requestObject(content.textValue().getBytes(StandardCharsets.UTF_8))
                        .path("answer")
                        .decimalValue())
                .isEqualByComparingTo("123456789012345678901.2500");

        // Each invalid input gets a fresh empty cache so a rejected entry can never be masked by,
        // or confused with, a previously stored one.
        for (String invalid : new String[] {
            "[{\"a\":1}]",
            "[]",
            "1",
            "\"text\"",
            "true",
            "null",
            "{\"a\":1,\"a\":2}",
            "{\"a\":1} {\"b\":2}",
            "{\"a\":1} trailing",
            "{\"a\":1}x",
            "{}{}",
            "{\"array\":[{\"key\":\"\\uD800\"}]}",
            "{\"array\":[{\"\\uDC00\":1}]}",
            "not json",
            "",
            "   "
        }) {
            var rejected = new LlmExactChatCache();
            assertThat(rejected.put(key, completion(invalid), 60))
                    .as("put <%s>", invalid)
                    .isFalse();
            assertThat(rejected.get(key)).as("get <%s>", invalid).isNull();
        }

        // A raw JSON escape (a single backslash followed by uD800) inside the quoted "content"
        // string; the outer response stays valid UTF-8, so only that escape must be rejected.
        String invalidBody =
                new String(completion("{\"k\":\"MARK\"}").body(), StandardCharsets.UTF_8).replace("MARK", "\\uD800");
        var rejected = new LlmExactChatCache();
        assertThat(rejected.put(key, GatewayResponse.json(200, invalidBody), 60))
                .as("put <unpaired>")
                .isFalse();
        assertThat(rejected.get(key)).as("get <unpaired>").isNull();
        var survivor = cache.get(key);
        assertThat(survivor).isNotNull();
        assertThat(OpenAiChatJson.object(survivor.body())
                        .path("choices")
                        .path(0)
                        .path("message")
                        .path("content")
                        .textValue())
                .isEqualTo(exact);
    }

    @Test
    void escapedLoneSurrogateInTheModelAliasIsNeverCachedOrReplayed() {
        for (String bad : new String[] {"\\uD800", "\\uDC00", "a\\uD800b", "a\\uDC00b"}) {
            String response = RESPONSE.replace("\"model\":\"gpt\"", "\"model\":\"" + bad + "\"");
            var cache = new LlmExactChatCache();
            var rejected = new LlmExactChatCache.Key("alias-" + bad.hashCode());
            assertThat(cache.put(rejected, GatewayResponse.json(200, response), 60))
                    .as(bad)
                    .isFalse();
            assertThat(cache.get(rejected)).as(bad).isNull();
        }
        for (String valid : new String[] {"\\uD83D\\uDE03", "\\u00e9", "gpt"}) {
            var cache = new LlmExactChatCache();
            var accepted = new LlmExactChatCache.Key("alias-valid-" + valid.hashCode());
            String response = RESPONSE.replace("\"model\":\"gpt\"", "\"model\":\"" + valid + "\"");
            assertThat(cache.put(accepted, GatewayResponse.json(200, response), 60))
                    .as(valid)
                    .isTrue();
            assertThat(cache.get(accepted)).as(valid).isNotNull();
        }
    }

    private static String replayContent(GatewayResponse response) {
        return OpenAiChatJson.object(response.body())
                .at("/choices/0/message/content")
                .textValue();
    }

    private static GatewayResponse completion(String content) {
        var response = (ObjectNode) request(RESPONSE);
        ((ObjectNode) response.path("choices").path(0).path("message")).put("content", content);
        return GatewayResponse.json(200, response.toString());
    }

    @Test
    void validUnicodeDoesNotMakeAssistantReasoningCacheable() {
        var history =
                """
                {"model":"gpt","messages":[
                  {"role":"assistant","content":"晴れ 😃","reasoning_content":"private"},
                  {"role":"user","content":"and tomorrow?"}]}
                """;
        assertThat(key(history)).isNull();
    }

    @Test
    void isolatedSurrogateInAnyMessageBypassesExactCache() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        assertThat(key(REQUEST.replace("hello", "\\uD800"), "caller-a", policy)).isNull();
        assertThat(key(REQUEST.replace("brief", "\\uDC00"), "caller-a", policy)).isNull();
    }

    @Test
    void malformedStopBypassesExactCache() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        for (String stop : List.of(
                "\"\\uD800\"", "\"\\uDC00\"", "[\"\\uD800\"]", "[\"STOP\",\"\\uDC00\"]", "null", "[\"END\",false]")) {
            String json = REQUEST.replace("[\"STOP\",\"END\"]", stop);
            assertThat(key(json, "caller-a", policy)).as("stop %s", stop).isNull();
        }
    }

    @Test
    void validUnicodeInStopKeepsDistinctExactCacheKeys() {
        var withoutStop = key(REQUEST.replace(",\"stop\":[\"STOP\",\"END\"]", ""));
        assertThat(withoutStop).isNotNull();
        for (String stop :
                List.of("\"\\uD83D\\uDE03\"", "[\"\\u00e9\",\"終了\"]", "\"\\\\uD800\"", "[\"\\\\uD800\",\"END\"]")) {
            String json = REQUEST.replace("[\"STOP\",\"END\"]", stop);
            assertThat(key(json)).as("stop %s", stop).isNotNull().isNotEqualTo(withoutStop);
        }
    }

    @Test
    void ordinaryUnicodeEscapesKeepExactCacheKey() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        assertThat(key(REQUEST.replace("hello", "\\uD83D\\uDE03 \\u00e9"), "caller-a", policy))
                .isNotNull();
        assertThat(key(REQUEST.replace("hello", "\\\\uD800"), "caller-a", policy))
                .isNotNull();
        assertThat(key(REQUEST.replace("hello", "こんにちは 世界"), "caller-a", policy))
                .isNotNull();
    }

    @Test
    void surrogatePairSplitAcrossTextBlocksBypassesExactCache() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        assertThat(exactKey(blocks("a\\uD83D", "\\uDE03b"), "caller-a", policy)).isNull();
        assertThat(exactKey(blocks("a\\uD83D\\uDE03b", "c"), "caller-a", policy))
                .isNotNull();
    }

    private static LlmExactChatCache.Key jsonObjectKey(String json, String identity, LlmRegistry.ChatPolicy policy) {
        return LlmExactChatCache.key(request(json), identity, List.of(PRIMARY, BACKUP), policy, false, true);
    }

    private static LlmExactChatCache.Key key(String json, String identity, LlmRegistry.ChatPolicy policy) {
        return LlmExactChatCache.key(request(json), identity, List.of(PRIMARY, BACKUP), policy);
    }

    private static LlmExactChatCache.Key exactKey(String json, String identity, LlmRegistry.ChatPolicy policy) {
        return LlmExactChatCache.key(request(json), identity, List.of(PRIMARY, BACKUP), policy, true);
    }

    private static String blocks(String... texts) {
        var parts = new StringBuilder();
        for (String text : texts) {
            if (!parts.isEmpty()) parts.append(',');
            parts.append("{\"type\":\"text\",\"text\":\"").append(text).append("\"}");
        }
        return "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":[" + parts
                + "]}],\"max_tokens\":100}";
    }

    @Test
    void textBlocksBypassExactCacheByDefault() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        assertThat(key(blocks("A", "B"), "caller-a", policy)).isNull();
        assertThat(key(blocks("B", "A"), "caller-a", policy)).isNull();
        assertThat(key(blocks("AB"), "caller-a", policy)).isNull();
    }

    @Test
    void whitespaceInsideATextBlockMattersWhenTheOptionIsOn() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        var plain = exactKey(blocks("hello world"), "caller-a", policy);
        var spaced = exactKey(blocks("hello  world"), "caller-a", policy);
        var padded = exactKey(blocks(" hello world "), "caller-a", policy);
        assertThat(plain).isNotNull();
        assertThat(spaced).isNotNull();
        assertThat(padded).isNotNull();
        assertThat(spaced.digest()).isNotEqualTo(plain.digest());
        assertThat(padded.digest()).isNotEqualTo(plain.digest());
        assertThat(padded.digest()).isNotEqualTo(spaced.digest());
    }

    @Test
    void blankTextBlocksAndMediaAreNotCachedWhenTheOptionIsOn() {
        var policy = new LlmRegistry.ChatPolicy(1, null, 60);
        assertThat(exactKey(blocks(""), "caller-a", policy)).isNull();
        assertThat(exactKey(blocks("   "), "caller-a", policy)).isNull();
        // The joined text is what must be nonblank, so an empty block beside text is still eligible.
        var withEmptyBlock = exactKey(blocks("A", ""), "caller-a", policy);
        assertThat(withEmptyBlock).isNotNull();
        assertThat(withEmptyBlock.digest())
                .isNotEqualTo(exactKey(blocks("A"), "caller-a", policy).digest());
        assertThat(exactKey(blocks("a".repeat(1024)), "caller-a", policy)).isNotNull();
        assertThat(exactKey(blocks("a".repeat(1025)), "caller-a", policy)).isNull();
        String media = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"A\"},"
                + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://example.invalid/a.png\"}}]}],"
                + "\"max_tokens\":100}";
        assertThat(exactKey(media, "caller-a", policy)).isNull();
        assertThat(key(media, "caller-a", policy)).isNull();
    }

    @Test
    void exactTextBlocksSettingIsOffByDefaultAndAcceptsOnlyTrueOrFalse() {
        assertThat(LlmExactChatCache.exactTextBlocks(null)).isFalse();
        assertThat(LlmExactChatCache.exactTextBlocks("")).isFalse();
        assertThat(LlmExactChatCache.exactTextBlocks("   ")).isFalse();
        assertThat(LlmExactChatCache.exactTextBlocks("true")).isTrue();
        assertThat(LlmExactChatCache.exactTextBlocks("TRUE")).isTrue();
        assertThat(LlmExactChatCache.exactTextBlocks("True")).isTrue();
        assertThat(LlmExactChatCache.exactTextBlocks(" true ")).isTrue();
        assertThat(LlmExactChatCache.exactTextBlocks("false")).isFalse();
        assertThat(LlmExactChatCache.exactTextBlocks("FALSE")).isFalse();
        assertThat(LlmExactChatCache.exactTextBlocks("  false  ")).isFalse();
        for (String invalid : new String[] {"yes", "1", "on", "true false", "maybe"}) {
            assertThatThrownBy(() -> LlmExactChatCache.exactTextBlocks(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS must be true or false")
                    .hasMessageNotContaining(invalid);
        }
    }

    @Test
    void unsupportedRequestShapesBypassCache() {
        assertThat(key(REQUEST.replace("\"max_tokens\":100", "\"stream\":true")))
                .isNull();
        assertThat(key(REQUEST.replace("\"max_tokens\":100", "\"response_format\":{\"type\":\"json_object\"}")))
                .isNull();
        assertThat(key(REQUEST.replace("\"max_tokens\":100", "\"reasoning_effort\":\"low\"")))
                .isNull();
        assertThat(key(REQUEST.replace("\"hello\"", "[{\"type\":\"text\",\"text\":\"hello\"}]")))
                .isNull();
        assertThat(LlmExactChatCache.key(
                        request(REQUEST), "caller-a", List.of(route("team", "primary", 1, 2, 0, LEAST_BUSY)), 9))
                .isNull();
        assertThat(LlmExactChatCache.key(request(REQUEST), null, List.of(PRIMARY), 9))
                .isNull();
    }

    @Test
    void replaysOnlyNormalizedJsonWithFreshMetadataAndOriginalUsage() {
        var cache = new LlmExactChatCache();
        var key = key(REQUEST);
        var upstream = new GatewayResponse(
                200,
                Map.of(
                        "content-type",
                        "application/json",
                        "x-clever-request-id",
                        "upstream-id",
                        "some-provider-header",
                        "sensitive"),
                RESPONSE.getBytes(StandardCharsets.UTF_8));

        cache.put(key, upstream, 60);
        var hit = cache.get(key);
        var second = cache.get(key);
        var json = OpenAiChatJson.object(hit.body());
        assertThat(hit.status()).isEqualTo(200);
        assertThat(hit.headers())
                .containsEntry("cache-control", "no-store")
                .doesNotContainKeys("x-clever-request-id", "some-provider-header");
        assertThat(json.path("id").textValue())
                .startsWith("chatcmpl-")
                .isNotEqualTo("provider-id")
                .isNotEqualTo(OpenAiChatJson.object(second.body()).path("id").textValue());
        assertThat(json.path("created").longValue())
                .isBetween(11L, Instant.now().getEpochSecond());
        assertThat(json.path("choices")).isEqualTo(request(RESPONSE).path("choices"));
        assertThat(json.path("usage")).isEqualTo(request(RESPONSE).path("usage"));
    }

    @Test
    void rejectsInconsistentUsageTotalsWhileLeavingTheStoredEntryIntact() {
        var cache = new LlmExactChatCache();
        var key = key(REQUEST);
        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 60)).isTrue();
        assertThat(cache.get(key)).isNotNull();

        var originalUsage = request(RESPONSE).path("usage");

        // A total below prompt + completion must never replace the previously replayed, consistent entry.
        var tooLow = GatewayResponse.json(200, RESPONSE.replace("\"total_tokens\":17", "\"total_tokens\":16"));
        assertThat(cache.put(key, tooLow, 60)).isFalse();
        assertThat(OpenAiChatJson.object(cache.get(key).body()).path("usage")).isEqualTo(originalUsage);

        // A total above prompt + completion (without a matching separate reasoning count) is likewise rejected.
        var tooHigh = GatewayResponse.json(200, RESPONSE.replace("\"total_tokens\":17", "\"total_tokens\":18"));
        assertThat(cache.put(key, tooHigh, 60)).isFalse();
        assertThat(OpenAiChatJson.object(cache.get(key).body()).path("usage")).isEqualTo(originalUsage);
    }

    @Test
    void rejectsOverflowingUsageTotalsInsteadOfThrowing() {
        // prompt + completion would overflow a signed 64-bit sum; the consistency check must decline it
        // gracefully (a miss) rather than overflow or throw.
        var cache = new LlmExactChatCache();
        var key = key(REQUEST);
        var overflow = GatewayResponse.json(
                200,
                RESPONSE.replace("\"prompt_tokens\":13", "\"prompt_tokens\":" + Long.MAX_VALUE)
                        .replace("\"completion_tokens\":4", "\"completion_tokens\":" + Long.MAX_VALUE)
                        .replace("\"total_tokens\":17", "\"total_tokens\":" + Long.MAX_VALUE));
        assertThat(cache.put(key, overflow, 60)).isFalse();
        assertThat(cache.get(key)).isNull();
    }

    @Test
    void plainTextReplayRejectsIsolatedSurrogateContentButKeepsValidTextReusable() {
        var cache = new LlmExactChatCache();
        var key = key(REQUEST);
        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 60)).isTrue();
        var retained = cache.get(key);
        assertThat(retained).isNotNull();
        assertThat(replayContent(retained)).isEqualTo("こんにちは");

        // An escape decoding to an isolated surrogate half is rejected and cannot evict the valid entry.
        for (String escape : List.of("\\uD800", "\\uDC00")) {
            var body = RESPONSE.replace("こんにちは", escape);
            assertThat(cache.put(key, GatewayResponse.json(200, body), 60))
                    .as("put <%s>", escape)
                    .isFalse();
            var survivor = cache.get(key);
            assertThat(survivor).as("get <%s>", escape).isNotNull();
            assertThat(replayContent(survivor)).isEqualTo("こんにちは");
        }

        // A surrogate pair, plain multilingual text and a literal backslash-u sequence stay reusable.
        for (String content : List.of("\\uD83D\\uDE03", "こんにちは", "\\\\uD800")) {
            var body = RESPONSE.replace("こんにちは", content);
            var fresh = new LlmExactChatCache();
            assertThat(fresh.put(key, GatewayResponse.json(200, body), 60))
                    .as("put <%s>", content)
                    .isTrue();
            var hit = fresh.get(key);
            assertThat(hit).as("get <%s>", content).isNotNull();
            assertThat(replayContent(hit))
                    .isEqualTo(request(body).at("/choices/0/message/content").textValue());
        }
    }

    @Test
    void acceptsInclusiveAndExactlyAccountedSeparateReasoningUsage() {
        var key = key(REQUEST);
        for (var total : List.of(17L, 18L)) {
            // total == 17: inclusive reasoning, the completion count already contains the reasoning tokens.
            // total == 18: separate reasoning, the total exceeds prompt + completion by exactly reasoning_tokens.
            var details = "\"completion_tokens_details\":{\"reasoning_tokens\":1}";
            var body = RESPONSE.replace("\"total_tokens\":17", "\"total_tokens\":" + total)
                    .replace("\"completion_tokens\":4,", "\"completion_tokens\":4," + details + ",");
            var expectedUsage = request(body).path("usage");
            assertThat(expectedUsage.path("total_tokens").longValue()).isEqualTo(total);
            assertThat(expectedUsage
                            .path("completion_tokens_details")
                            .path("reasoning_tokens")
                            .longValue())
                    .isEqualTo(1);

            var cache = new LlmExactChatCache();
            assertThat(cache.put(key, GatewayResponse.json(200, body), 60)).isTrue();
            var hit = cache.get(key);
            assertThat(hit).isNotNull();
            assertThat(OpenAiChatJson.object(hit.body()).path("usage")).isEqualTo(expectedUsage);
        }
    }

    @Test
    void doesNotAdmitStreamingErrorsTruncationRefusalsOrUnexpectedPayload() {
        var cache = new LlmExactChatCache();
        var key = key(REQUEST);
        for (var unsafe : List.of(
                GatewayResponse.stream(200, Map.of(), sink -> {}),
                GatewayResponse.json(502, RESPONSE),
                GatewayResponse.text(200, RESPONSE),
                GatewayResponse.json(200, RESPONSE.replace("\"stop\"", "\"length\"")),
                GatewayResponse.json(200, RESPONSE.replace("\"stop\"", "\"content_filter\"")),
                GatewayResponse.json(200, RESPONSE.replace("\"content\":", "\"refusal\":\"refused\",\"content\":")),
                GatewayResponse.json(
                        200, RESPONSE.replace("\"content\":", "\"reasoning_content\":\"text\",\"content\":")),
                GatewayResponse.json(
                        200, RESPONSE.replace("\"total_tokens\":17", "\"unexpected\":0,\"total_tokens\":17")),
                GatewayResponse.json(200, RESPONSE + "{}"))) {
            cache.put(key, unsafe, 60);
            assertThat(cache.get(key)).isNull();
        }
    }

    @Test
    void enforcesExpiryCountAndByteBudgetsWithReplacement() {
        var now = new AtomicLong(Long.MAX_VALUE - TimeUnit.MILLISECONDS.toNanos(50));
        var cache = new LlmExactChatCache(2, 8 * 1024, now::get);
        var first = key(REQUEST);
        var second = key(REQUEST.replace("hello", "second"));
        var third = key(REQUEST.replace("hello", "third"));
        var response = GatewayResponse.json(200, RESPONSE);
        cache.put(first, response, 1);
        cache.put(second, response, 2);
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(800));
        assertThat(cache.get(first)).isNotNull();
        cache.put(third, response, 3);
        assertThat(cache.get(second)).isNull();
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        assertThat(cache.get(first)).isNull();
        cache.put(third, response, 30);
        now.addAndGet(TimeUnit.SECONDS.toNanos(3));
        assertThat(cache.get(third)).isNotNull();

        var byteBound = new LlmExactChatCache(10, 450, now::get);
        byteBound.put(first, response, 60);
        assertThat(byteBound.get(first)).isNotNull();
        byteBound.put(second, response, 60);
        assertThat(byteBound.get(first)).isNull();
        assertThat(byteBound.get(second)).isNotNull();

        var cacheWithSizeLimit = new LlmExactChatCache();
        cacheWithSizeLimit.put(first, GatewayResponse.json(200, RESPONSE.replace("こんにちは", "x".repeat(256 * 1024))), 60);
        assertThat(cacheWithSizeLimit.get(first)).isNull();
        cacheWithSizeLimit.put(first, response, 604801);
        assertThat(cacheWithSizeLimit.get(first)).isNull();
    }

    @Test
    void promotesOnlyTheServedVersionAndKeepsItsExpiry() {
        var now = new AtomicLong(0);
        var cache = new LlmExactChatCache(4, 8192, now::get);
        var source = key(REQUEST);
        var paraphrase = key(REQUEST.replace("hello", "paraphrase"));
        var response = GatewayResponse.json(200, RESPONSE);

        cache.put(source, response, 1);
        var old = cache.read(source);
        cache.put(source, response, 2);
        cache.promote(source, paraphrase, old);
        assertThat(cache.get(paraphrase)).isNull();

        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        cache.promote(source, paraphrase, cache.read(source));
        assertThat(cache.get(paraphrase)).isNotNull();
        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertThat(cache.get(source)).isNull();
        assertThat(cache.get(paraphrase)).isNull();
    }

    @Test
    void isolatesWarmValidatedRepliesByHealthPolicyAndTargetIdentity() {
        var cache = new LlmExactChatCache();
        var policy = new LlmHealthPolicy(3, 30_000);
        var otherPolicy = new LlmHealthPolicy(5, 60_000);
        var base = new LlmHealthStore.Target("model", 1, "primary", 2, policy);
        var route = healthRoute(base);
        var same = healthRoute(new LlmHealthStore.Target("model", 1, "primary", 2, policy));
        var changedPolicy = healthRoute(new LlmHealthStore.Target("model", 1, "primary", 2, otherPolicy));
        var changedTarget = healthRoute(new LlmHealthStore.Target("other-model", 1, "primary", 2, policy));

        var key = LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(route), 9);
        var sameKey = LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(same), 9);
        var changedPolicyKey = LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(changedPolicy), 9);
        var changedTargetKey = LlmExactChatCache.key(request(REQUEST), "caller-a", List.of(changedTarget), 9);
        assertThat(key).isNotNull();
        assertThat(sameKey).isEqualTo(key);
        assertThat(changedPolicyKey).isNotEqualTo(key);
        assertThat(changedTargetKey).isNotEqualTo(key);

        assertThat(cache.put(key, GatewayResponse.json(200, RESPONSE), 60)).isTrue();
        assertThat(cache.get(key)).isNotNull();
        assertThat(cache.get(sameKey)).isNotNull();
        // A warm validated reply must never be served for another health policy or target identity.
        assertThat(cache.get(changedPolicyKey)).isNull();
        assertThat(cache.get(changedTargetKey)).isNull();
    }

    private static LlmRegistry.Route healthRoute(LlmHealthStore.Target target) {
        return new LlmRegistry.Route(
                "team",
                "gpt",
                "model",
                1,
                "primary",
                2,
                "https://example.invalid/v1",
                0,
                "openai",
                FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                new LlmHealthStore.Candidate(target, LlmHealthStore.Phase.HEALTHY),
                "deployment",
                LlmRegistry.Capability.CHAT);
    }

    @Test
    void jsonKeysIgnoreOnlyIncompatibleTargets() {
        var policy = new LlmRegistry.ChatPolicy(9, null, 60);
        var anthropic = new LlmRegistry.Route(
                "team",
                "gpt",
                "model",
                1,
                "anthropic",
                3,
                "https://example.invalid/v1",
                1,
                "anthropic",
                FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "deployment",
                LlmRegistry.Capability.CHAT);
        var body = request(REQUEST);
        body.putObject("response_format").put("type", "json_object");
        // With the JSON-object opt-in, an incompatible target cannot serve the reply and must not split the key.
        var primary = LlmExactChatCache.key(body, "caller-a", List.of(PRIMARY), policy, false, true);
        assertThat(primary).isNotNull();
        assertThat(LlmExactChatCache.key(body, "caller-a", List.of(PRIMARY, anthropic), policy, false, true))
                .isEqualTo(primary);
        // A route list with only incompatible targets has nothing that can produce a reusable JSON object.
        assertThat(LlmExactChatCache.key(body, "caller-a", List.of(anthropic), policy, false, true))
                .isNull();
        // The compatible OpenAI backup is a real alternative and must still distinguish the key.
        assertThat(LlmExactChatCache.key(body, "caller-a", List.of(PRIMARY, BACKUP), policy, false, true))
                .isNotNull()
                .isNotEqualTo(primary);
        // Plain text still fingerprints every configured route.
        var plain = request(REQUEST);
        var text = LlmExactChatCache.key(plain, "caller-a", List.of(PRIMARY), policy);
        assertThat(text).isNotNull();
        assertThat(LlmExactChatCache.key(plain, "caller-a", List.of(PRIMARY, anthropic), policy))
                .isNotNull()
                .isNotEqualTo(text);
    }

    @Test
    void jsonKeysTrackTranslatedVertexTargetsIncludingProviderRotation() {
        var policy = new LlmRegistry.ChatPolicy(9, null, 60);
        var body = request(REQUEST);
        body.putObject("response_format").put("type", "json_object");
        var vertex = vertexRoute("gemini-2.5-flash", 1);
        var updated = vertexRoute("gemini-2.5-flash", 2);
        var single = LlmExactChatCache.key(body, "caller", List.of(vertex), policy, false, true);
        var mixed = LlmExactChatCache.key(body, "caller", List.of(vertex, PRIMARY), policy, false, true);
        assertThat(single).isNotNull();
        assertThat(mixed).isNotNull().isNotEqualTo(single);
        assertThat(LlmExactChatCache.key(body, "caller", List.of(updated, PRIMARY), policy, false, true))
                .isNotEqualTo(mixed);
        assertThat(LlmExactChatCache.key(body, "caller", List.of(PRIMARY), policy, false, true))
                .isNotEqualTo(mixed);
        assertThat(LlmExactChatCache.key(body, "caller", List.of(vertex), policy, false, false))
                .isNull();
        for (String other : List.of("claude-sonnet-4-6@default", "unrecognized")) {
            var incompatible = vertexRoute(other, 1);
            assertThat(LlmExactChatCache.key(body, "caller", List.of(incompatible), policy, false, true))
                    .isNull();
            assertThat(LlmExactChatCache.key(body, "caller", List.of(vertex, incompatible), policy, false, true))
                    .isEqualTo(single);
        }
    }

    private static LlmRegistry.Route vertexRoute(String model, long providerVersion) {
        return new LlmRegistry.Route(
                "team",
                "gpt",
                "model",
                1,
                "vertex",
                providerVersion,
                "https://example.invalid/v1",
                0,
                "vertex",
                FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                model,
                LlmRegistry.Capability.CHAT);
    }

    private static LlmExactChatCache.Key key(String json) {
        return LlmExactChatCache.key(
                OpenAiChatJson.request(json.getBytes(StandardCharsets.UTF_8)), "caller-a", List.of(PRIMARY, BACKUP), 9);
    }

    private static ObjectNode request(String json) {
        return OpenAiChatJson.object(json.getBytes(StandardCharsets.UTF_8));
    }

    private static LlmRegistry.Route route(
            String team,
            String provider,
            long modelVersion,
            long providerVersion,
            int priority,
            LlmRegistry.RoutingStrategy strategy) {
        return new LlmRegistry.Route(
                team,
                "gpt",
                "model",
                modelVersion,
                provider,
                providerVersion,
                "https://example.invalid/v1",
                priority,
                "openai",
                strategy,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "deployment",
                LlmRegistry.Capability.CHAT);
    }
}
