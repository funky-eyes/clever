package icu.funkye.clever.llm;

import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRealtimeWireTest {
    @Test
    void acceptsExactlyOneLiteralModelAliasAndPinsTheValidatedAddress() {
        assertThat(LlmRealtimeWire.alias("model=alias_1-2.3")).isEqualTo("alias_1-2.3");
        for (String invalid : new String[] {
            null,
            "",
            "model=",
            "model=a&model=b",
            "model=a&call_id=b",
            "model=%41",
            "model=a/b",
            "model=" + "a".repeat(129)
        }) {
            assertThatThrownBy(() -> LlmRealtimeWire.alias(invalid)).isInstanceOf(OpenAiApi.Failure.class);
        }
        var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1", "192.0.2.1"), false);
        var target = LlmRealtimeWire.target(URI.create("https://127.0.0.1:8443/root/v1/"), "model-2.0", policy);
        assertThat(target.tls()).isTrue();
        assertThat(target.host()).isEqualTo("127.0.0.1");
        assertThat(target.address().getAddress().getHostAddress()).isEqualTo("127.0.0.1");
        assertThat(target.address().getPort()).isEqualTo(8443);
        assertThat(target.uri()).isEqualTo(URI.create("wss://127.0.0.1:8443/root/v1/realtime?model=model-2.0"));
        assertThat(LlmRealtimeWire.target(URI.create("http://127.0.0.1"), "model", policy)
                        .uri())
                .isEqualTo(URI.create("ws://127.0.0.1/realtime?model=model"));
        for (String invalid : Set.of(
                "https://user@127.0.0.1/v1",
                "https://127.0.0.1/v1?p=q",
                "https://127.0.0.1/v1#fragment",
                "https://127.0.0.1/a/../v1",
                "https://127.0.0.1/v1%2fadmin",
                "wss://127.0.0.1/v1",
                "file:/v1",
                "http://192.0.2.1/v1")) {
            assertThatThrownBy(() -> LlmRealtimeWire.target(URI.create(invalid), "upstream", policy))
                    .isInstanceOf(RuntimeException.class);
        }
        for (String invalid : new String[] {null, "model?key=secret", "model/other", "sdk model"}) {
            assertThatThrownBy(() -> LlmRealtimeWire.target(URI.create("https://127.0.0.1/v1"), invalid, policy))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThat(LlmRealtimeWire.validSecret("key-safe_123")).isTrue();
        for (String invalid : new String[] {null, "", "two fields", "line\rbreak", "密钥"}) {
            assertThat(LlmRealtimeWire.validSecret(invalid)).isFalse();
        }
    }

    @Test
    void funAsrReplacesDashScopeCompatibilitySuffixesButKeepsTheProxyPrefix() {
        var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1", "192.0.2.1"), false);
        for (String path : Set.of(
                "/proxy", "/proxy/v1", "/proxy/api/v1/", "/proxy/compatible-mode/v1", "/proxy/api-ws/v1/inference")) {
            assertThat(LlmFunAsrWire.target(URI.create("https://127.0.0.1:8443" + path), policy)
                            .uri())
                    .isEqualTo(URI.create("wss://127.0.0.1:8443/proxy/api-ws/v1/inference"));
        }
        for (String base : Set.of(
                "http://192.0.2.1",
                "https://127.0.0.1?unsafe=query",
                "https://user@127.0.0.1",
                "https://127.0.0.1/proxy/../v1")) {
            assertThatThrownBy(() -> LlmFunAsrWire.target(URI.create(base), policy))
                    .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void parsesBoundedStrictTextAndPreservesOnlyTheAuthorizedTarget() {
        for (String bad : new String[] {
            null,
            "[]",
            "{}",
            "{\"type\":null}",
            "{\"type\":1}",
            "{\"type\":\"x\"}{\"type\":\"y\"}",
            "{\"type\":\"x\",\"type\":\"y\"}",
            "{\"type\":\"x\",\"nested\":{\"model\":\"a\",\"model\":\"b\"}}",
            "x".repeat(WebSocketEndpoint.MAX_MESSAGE_BYTES + 1),
            "你".repeat(WebSocketEndpoint.MAX_MESSAGE_BYTES / 2)
        }) {
            assertThat(LlmRealtimeWire.event(bad)).isNull();
        }
        assertThat(
                        forward(
                                """
                {"type":"session.update","model":"public-model","session":{"type":"realtime","model":"public-model",
                 "instructions":"用中文回答","tools":[{"type":"function","name":"get_weather"}]}}
                """))
                .isEqualTo("{\"type\":\"session.update\",\"session\":{\"type\":\"realtime\",\"model\":\"native-model\","
                        + "\"instructions\":\"用中文回答\",\"tools\":[{\"type\":\"function\",\"name\":\"get_weather\"}]}}");
        assertThat(forward("{\"type\":\"response.create\",\"response\":{\"model\":\"public-model\",\"tools\":null}}"))
                .isEqualTo("{\"type\":\"response.create\",\"response\":{\"tools\":null}}");
        assertThat(forward("{\"type\":\"response.create\"}")).isEqualTo("{\"type\":\"response.create\"}");
        for (String bad : Set.of(
                "{\"type\":\"session.update\"}",
                "{\"type\":\"session.update\",\"session\":null}",
                "{\"type\":\"session.update\",\"session\":{\"type\":\"transcription\"}}",
                "{\"type\":\"session.update\",\"session\":{\"model\":\"other-model\"}}",
                "{\"type\":\"session.update\",\"session\":{\"tools\":[{\"type\":\"mcp\"}]}}",
                "{\"type\":\"response.create\",\"response\":{\"tools\":{}}}",
                "{\"type\":\"response.create\",\"response\":{\"model\":null}}",
                "{\"type\":\"response.create\",\"model\":\"native-model\"}",
                "{\"type\":\"unknown\"}")) {
            assertThat(forward(bad)).isNull();
        }
        var audio = " {\"type\":\"input_audio_buffer.append\", \"audio\": \"AQD/fw==\"} ";
        assertThat(forward(audio)).isEqualTo(audio);
        String created =
                "{\"type\":\"session.created\",\"session\":{\"model\":\"native-model\",\"client_secret\":\"private\",\"clientSecret\":\"legacy\"}}";
        assertThat(LlmRealtimeWire.supplierEvent(created, LlmRealtimeWire.event(created), "public-model"))
                .isEqualTo("{\"type\":\"session.created\",\"session\":{\"model\":\"public-model\"}}");
        String delta = "{\"type\":\"response.output_audio.delta\",\"delta\":\"AQD/fw==\"}";
        assertThat(LlmRealtimeWire.supplierEvent(delta, LlmRealtimeWire.event(delta), "public-model"))
                .isEqualTo(delta);
    }

    @Test
    void rejectsUnpairedSurrogatesInEventTextAndDecodedKeysWithoutRejectingSupplementaryCharacters() {
        for (String bad : new String[] {
            "\"\\uD800\"",
            "\"\\uDC00\"",
            "{\"\\uD800\":1}",
            "[{\"part\":\"x\\uDC00y\"}]",
            "\"" + Character.MIN_HIGH_SURROGATE + "\""
        }) {
            assertThat(LlmRealtimeWire.event("{\"type\":\"response.create\",\"data\":" + bad + "}"))
                    .isNull();
        }
        String valid =
                """
                {"type":"conversation.item.create","item":{"\\uD83D\\uDE80":["\\uD83D\\uDE80","中文🚀","\\\\uD800"]}}
                """;
        var item = LlmRealtimeWire.event(valid).path("item").path("🚀");
        assertThat(item.get(0).stringValue()).isEqualTo("🚀");
        assertThat(item.get(1).stringValue()).isEqualTo("中文🚀");
        assertThat(item.get(2).stringValue()).isEqualTo("\\uD800");
        assertThat(forward(valid)).isEqualTo(valid);
    }

    @Test
    void funAsrCommandsRejectLoneSurrogatesInEscapesKeysAndRawText() {
        String id = "0f3aab5c6d7e8f4a2b1c9d0e1f2a3b4c";
        String run = "{\"header\":{\"action\":\"run-task\",\"task_id\":\"%s\",\"streaming\":\"duplex\"},"
                + "\"payload\":{\"task_group\":\"audio\",\"task\":\"asr\",\"function\":\"recognition\",\"model\":\"alias\"%s}}";
        for (String bad : new String[] {
            ",\"options\":{\"format\":\"\\uD800\"}",
            ",\"options\":{\"format\":\"a\\uDC00b\"}",
            ",\"options\":{\"\\uD83D\":1}",
            ",\"options\":{\"nested\":[{\"\\uDC00\":\"x\"}]}",
            ",\"options\":{\"format\":\"" + Character.MIN_HIGH_SURROGATE + "\"}"
        }) {
            assertThat(LlmFunAsrWire.start(run.formatted(id, bad))).as(bad).isNull();
            String finish = "{\"header\":{\"action\":\"finish-task\",\"task_id\":\"" + id
                    + "\"},\"payload\":{\"input\":{}" + bad + "}}";
            assertThat(LlmFunAsrWire.finish(finish, id)).as(bad).isNull();
        }
        assertThat(LlmFunAsrWire.start(run.formatted(id, ",\"options\":{\"format\":\"\\uD83D\\uDE00 中文\"}")))
                .isNotNull();
        var completed = LlmFunAsrWire.finish(
                "{\"header\":{\"action\":\"finish-task\",\"task_id\":\"" + id
                        + "\",\"streaming\":\"duplex\"},\"payload\":{\"input\":{},\"note\":\"\\uD83D\\uDE00 中文\"}}",
                id);
        assertThat(completed).isNotNull();
        assertThat(completed.at("/payload/note").stringValue()).isEqualTo("😀 中文");
        String generated = "{\"header\":{\"event\":\"result-generated\",\"task_id\":\"" + id
                + "\"},\"payload\":{\"usage\":{\"duration\":2.5}%s}}";
        for (String bad : new String[] {
            ",\"output\":{\"sentence\":{\"text\":\"\\uD800\"}}",
            ",\"output\":{\"sentence\":{\"text\":\"a\\uDC00b\"}}",
            ",\"output\":{\"sentence\":{\"\\uD800\":1}}",
            ",\"output\":{\"sentence\":{\"text\":\"" + Character.MIN_LOW_SURROGATE + "\"}}"
        }) {
            assertThat(LlmFunAsrWire.received(generated.formatted(bad), id))
                    .as(bad)
                    .isNull();
        }
        var valid = LlmFunAsrWire.received(
                generated.formatted(",\"output\":{\"sentence\":{\"\\uD83D\\uDE00\":\"\\uD83D\\uDE00 中文\"}}"), id);
        assertThat(valid.kind()).isEqualTo("result-generated");
        assertThat(valid.durationMillis()).isEqualTo(2500L);
        assertThat(valid.body().at("/payload/output/sentence/😀").stringValue()).isEqualTo("😀 中文");
        assertThat(LlmFunAsrWire.received(generated.formatted(""), id).kind()).isEqualTo("result-generated");
    }

    private static String forward(String text) {
        return LlmRealtimeWire.callerEvent(text, LlmRealtimeWire.event(text), "public-model", "native-model");
    }

    @Test
    void accountsOnlyDistinctConsistentTerminalReportsAndBoundsTheLedger() {
        var usage = new LlmRealtimeWire.Usage();
        assertThat(usage.counts()).isNull();
        assertThat(usage.observe(LlmRealtimeWire.event("{\"type\":\"response.created\"}")))
                .isTrue();
        assertThat(
                        usage.observe(
                                done(
                                        "resp-a",
                                        "{\"input_tokens\":2,\"output_tokens\":3,\"total_tokens\":5,\"input_token_details\":{\"cached_tokens\":1}}")))
                .isTrue();
        assertThat(usage.observe(done("resp-a", "{}"))).isTrue();
        assertThat(usage.counts()).isEqualTo(new LlmUsageStore.Counts(2L, 3L, 1L, 5L));
        assertThat(usage.observe(done("resp-b", "{\"input_tokens\":7,\"output_tokens\":2,\"total_tokens\":9}")))
                .isTrue();
        assertThat(usage.counts()).isEqualTo(new LlmUsageStore.Counts(9L, 5L, null, 14L));
        for (String bad : Set.of(
                "{}",
                "{\"input_tokens\":2,\"output_tokens\":3,\"total_tokens\":4}",
                "{\"input_tokens\":-2,\"output_tokens\":3,\"total_tokens\":1}",
                "{\"input_tokens\":2147483648,\"output_tokens\":0,\"total_tokens\":2147483648}",
                "{\"input_tokens\":2,\"output_tokens\":3,\"total_tokens\":5,\"input_token_details\":{\"cached_tokens\":3}}")) {
            assertThat(usage.observe(done("bad", bad))).isFalse();
        }
        assertThat(usage.observe(done("invalid.id", "null"))).isFalse();
        assertThat(usage.observe(done("resp-c", "null"))).isTrue();
        assertThat(usage.counts()).isNull();
        for (int sequence = 3; sequence < 512; sequence++) {
            assertThat(usage.hasCapacity()).isTrue();
            assertThat(usage.observe(done("bounded-" + sequence, "null"))).isTrue();
        }
        assertThat(usage.hasCapacity()).isFalse();
        assertThat(usage.observe(done("resp-overflow", "null"))).isFalse();
        assertThat(usage.observe(done("resp-c", "null"))).isTrue();
    }

    @Test
    void transcriptionUsesDistinctAudioPartsAndSharesTheBoundedLedger() {
        var usage = new LlmRealtimeWire.Usage();
        String tokens = "{\"type\":\"tokens\",\"input_tokens\":3,\"output_tokens\":2,\"total_tokens\":5}";
        String duration = "{\"type\":\"duration\",\"seconds\":2.3}";
        assertThat(usage.observe(transcription("item", 0, duration))).isTrue();
        assertThat(usage.counts()).isNull();
        assertThat(usage.observe(transcription("item", -1, tokens))).isFalse();
        assertThat(usage.observe(transcription("item", 0, "{\"type\":\"tokens\"}")))
                .isFalse();
        assertThat(usage.observe(transcription("item", 0, tokens))).isTrue();
        assertThat(usage.observe(transcription("item", 0, tokens))).isTrue();
        assertThat(usage.observe(transcription("item", 1, tokens))).isTrue();
        assertThat(usage.observe(done(
                        "item",
                        "{\"input_tokens\":4,\"output_tokens\":1,\"total_tokens\":5,"
                                + "\"input_token_details\":{\"cached_tokens\":2}}")))
                .isTrue();
        assertThat(usage.counts()).isEqualTo(new LlmUsageStore.Counts(10L, 5L, 2L, 15L));
        for (int index = 2; index < 511; index++) {
            assertThat(usage.observe(transcription("item", index, tokens))).isTrue();
        }
        assertThat(usage.hasCapacity()).isFalse();
        assertThat(usage.observe(transcription("item", 511, tokens))).isFalse();
        assertThat(usage.observe(transcription("item", 510, tokens))).isTrue();
    }

    private static tools.jackson.databind.node.ObjectNode transcription(String item, int index, String usage) {
        return LlmRealtimeWire.event(
                """
                {"type":"conversation.item.input_audio_transcription.completed","item_id":"%s",
                "content_index":%d,"usage":%s}
                """
                        .formatted(item, index, usage));
    }

    private static tools.jackson.databind.node.ObjectNode done(String id, String usage) {
        return LlmRealtimeWire.event(
                "{\"type\":\"response.done\",\"response\":{\"id\":\"" + id + "\",\"usage\":" + usage + "}}");
    }
}
