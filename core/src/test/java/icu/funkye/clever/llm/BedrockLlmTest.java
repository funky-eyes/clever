package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.junit.jupiter.api.Assertions.*;

class BedrockLlmTest {
    private static final String MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String TITAN = "amazon.titan-embed-text-v2:0";
    private static final String COHERE = "cohere.embed-multilingual-v3";
    private static final String ACCESS = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String SESSION = "test-sts-token";
    private static final Instant SIGNED_AT = Instant.parse("2015-08-30T12:36:00Z");
    private static final String CREDENTIAL =
            """
            {"region":"us-east-1","access_key_id":"%s","secret_access_key":"%s","session_token":"%s"}
            """
                    .formatted(ACCESS, SECRET, SESSION);
    private static final String CHAT =
            """
            {"model":"alias","messages":[{"role":"user","content":"Hello"}]}
            """;

    private static final Duration BUDGET = Duration.ofSeconds(3);
    private final BedrockLlm provider = new BedrockLlm(Clock.fixed(SIGNED_AT, ZoneOffset.UTC));

    @Test
    void matchesAwsSdkSigV4VectorWithEncodedModelAndTemporaryCredentials() {
        var headers = BedrockSigV4.headers(
                URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/model/"
                        + "anthropic.claude-3-haiku-20240307-v1%3A0/converse"),
                bytes("{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"Hello\"}]}]}"),
                "us-east-1",
                ACCESS,
                SECRET,
                SESSION,
                "application/json",
                SIGNED_AT);
        assertEquals(SESSION, headers.get("x-amz-security-token"));
        // The AWS Java SDK 2.40.16 signer, using the same immutable POST and fixed timestamp.
        assertEquals(
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20150830/us-east-1/bedrock/aws4_request, "
                        + "SignedHeaders=accept;content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token, "
                        + "Signature=b3cc4f44d7cd67dd1572736ced730011d196e5c90823ac96d6a951a0ae4fbdd5",
                headers.get("authorization"));
        assertFalse(headers.containsValue(SECRET));
    }

    @Test
    void pinsProductionEndpointAndRejectsUnsupportedModelsAndRequests() throws Exception {
        URI valid = URI.create("https://bedrock-runtime.us-east-1.amazonaws.com");
        assertDoesNotThrow(() -> BedrockLlm.validateCredential(valid, CREDENTIAL));
        assertThrows(
                IllegalArgumentException.class,
                () -> BedrockLlm.validateCredential(
                        URI.create("https://bedrock-runtime.us-west-2.amazonaws.com"), CREDENTIAL));
        for (String url : List.of(
                "http://bedrock-runtime.us-east-1.amazonaws.com",
                "https://bedrock-runtime.us-east-1.amazonaws.com.invalid",
                "https://example.com",
                "https://bedrock-runtime.us-east-1.amazonaws.com:8443",
                "https://bedrock-runtime.us-east-1.amazonaws.com/?token=xyz",
                "http://127.0.0.1:1234/fixture/../target")) {
            assertThrows(IllegalArgumentException.class, () -> BedrockLlm.validateBase(URI.create(url)));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> BedrockLlm.validateCredential(CREDENTIAL.replace(SESSION, "not a token")));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.CHAT, TITAN));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.EMBEDDINGS, "unverified.embed-model"));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.EMBEDDINGS, MODEL));
        assertFalse(provider.supportsRequest(
                null, embedding("""
                {"model":"alias","input":[10,20]}
                """), TITAN));
        assertFalse(provider.supportsRequest(
                null,
                embedding("""
                {"model":"alias","input":"Hello","dimensions":17}
                """),
                TITAN));
        assertFalse(provider.supportsRequest(
                chat(
                        """
                {"model":"alias","response_format":{"type":"json_object"},
                 "messages":[{"role":"user","content":"Hello"}]}
                """),
                null,
                MODEL));
        assertThrows(
                IllegalArgumentException.class,
                () -> provider.prepare(
                        chat(CHAT),
                        null,
                        model(MODEL, LlmRegistry.Capability.CHAT),
                        URI.create("https://example.com"),
                        CREDENTIAL,
                        null,
                        System.nanoTime() + BUDGET.toNanos(),
                        RequestAbortSignal.NONE,
                        () -> {}));
    }

    @Test
    void sendsSignedConverseAndInvokeRequestsOverRealHttp() throws Exception {
        var seen = new AtomicReference<List<String>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixture/model/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                byte[] body = exchange.getRequestBody().readAllBytes();
                var headers = exchange.getRequestHeaders();
                seen.set(List.of(
                        path,
                        headers.getFirst("Authorization"),
                        headers.getFirst("Content-Type"),
                        headers.getFirst("x-amz-security-token"),
                        headers.getFirst("Host"),
                        new String(body, StandardCharsets.UTF_8)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] result;
                if (path.endsWith("/invoke")) {
                    var reply = JSON.createObjectNode().put("inputTextTokenCount", 1);
                    var vector = reply.putArray("embedding");
                    for (int i = 0; i < 256; i++) vector.add(0.25);
                    result = JSON.writeValueAsBytes(reply);
                } else {
                    result = bytes(
                            """
                            {"output":{"message":{"role":"assistant","content":[{"toolUse":{
                              "toolUseId":"id-2","name":"weather","input":{"city":"Paris"}}}]}},
                             "stopReason":"tool_use","usage":{"inputTokens":21,"outputTokens":7,"totalTokens":28}}
                            """);
                }
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/fixture");
        try (var http = new ApacheLlmTransport(1, BUDGET)) {
            var chat = chat(
                    """
                    {"model":"alias","max_tokens":20,"temperature":0.5,"tool_choice":"required",
                     "tools":[{"type":"function","function":{"name":"weather","parameters":{"type":"object"}}}],
                     "messages":[{"role":"system","content":"Check the weather."},{"role":"user","content":"Weather?"},
                       {"role":"assistant","content":null,"tool_calls":[{"id":"id-1","type":"function",
                         "function":{"name":"weather","arguments":"{}"}}, {"id":"id-2","type":"function",
                         "function":{"name":"weather","arguments":"{}"}}]},
                       {"role":"tool","tool_call_id":"id-1","content":"initial result"},
                       {"role":"developer","content":[{"type":"text","text":"Use Celsius."}]},
                       {"role":"tool","tool_call_id":"id-2","content":"second result"},
                       {"role":"user","content":"Summarize both."}]}
                    """);
            var request = provider.prepare(
                    chat,
                    null,
                    model(MODEL, LlmRegistry.Capability.CHAT),
                    base,
                    CREDENTIAL,
                    http,
                    System.nanoTime() + BUDGET.toNanos(),
                    RequestAbortSignal.NONE,
                    () -> {});
            var response = http.send(request, BUDGET, 64 * 1024, RequestAbortSignal.NONE);
            var raw = seen.get();
            assertEquals("/fixture/model/anthropic.claude-3-haiku-20240307-v1%3A0/converse", raw.get(0));
            assertEquals(request.headers().get("authorization"), raw.get(1));
            assertTrue(raw.get(2).equalsIgnoreCase("application/json"));
            assertEquals(SESSION, raw.get(3));
            assertEquals(base.getRawAuthority(), raw.get(4));
            var wire = JSON.readTree(raw.get(5));
            assertEquals(
                    "id-1",
                    wire.at("/messages/2/content/0/toolResult/toolUseId").asText());
            assertEquals("Check the weather.", wire.at("/system/0/text").asText());
            assertEquals(1, wire.path("system").size());
            assertEquals(
                    "id-2",
                    wire.at("/messages/2/content/1/toolResult/toolUseId").asText());
            assertTrue(wire.at("/messages/2/content/2/text").asText().contains("application instruction"));
            assertEquals("Use Celsius.", wire.at("/messages/2/content/3/text").asText());
            assertEquals(
                    "Summarize both.", wire.at("/messages/2/content/4/text").asText());
            assertTrue(wire.at("/toolConfig/toolChoice/any").isObject());
            assertEquals(20, wire.at("/inferenceConfig/maxTokens").asInt());
            var output = OpenAiChatJson.response(
                    provider.chatResponse(response.body()), "alias", OpenAiTools.selection(chat));
            assertEquals("tool_calls", output.at("/choices/0/finish_reason").asText());
            assertEquals(
                    "Paris",
                    JSON.readTree(output.at("/choices/0/message/tool_calls/0/function/arguments")
                                    .asText())
                            .path("city")
                            .asText());
            assertEquals(28, output.at("/usage/total_tokens").asInt());

            var input = embedding(
                    """
                    {"model":"alias","input":"Hello","dimensions":256,"encoding_format":"base64"}
                    """);
            request = provider.prepare(
                    null,
                    input,
                    model(TITAN, LlmRegistry.Capability.EMBEDDINGS),
                    base,
                    CREDENTIAL,
                    http,
                    System.nanoTime() + BUDGET.toNanos(),
                    RequestAbortSignal.NONE,
                    () -> {});
            response = http.send(request, BUDGET, 64 * 1024, RequestAbortSignal.NONE);
            assertEquals(
                    "/fixture/model/amazon.titan-embed-text-v2%3A0/invoke",
                    seen.get().getFirst());
            assertEquals(
                    256, JSON.readTree(seen.get().getLast()).path("dimensions").asInt());
            var mapped = provider.embeddingsResponse(response.body(), input, TITAN);
            var vectors = OpenAiEmbeddings.response(JSON.writeValueAsBytes(mapped), "alias", input);
            byte[] decoded =
                    Base64.getDecoder().decode(vectors.at("/data/0/embedding").textValue());
            assertEquals(256 * Float.BYTES, decoded.length);
            assertArrayEquals(new byte[] {0, 0, (byte) 0x80, 0x3e}, java.util.Arrays.copyOf(decoded, 4));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mapsNativeCohereVectorsAndRejectsWrongDimensions() {
        var input = embedding(
                """
                {"model":"alias","input":["one","two"],"encoding_format":"float"}
                """);
        assertTrue(provider.supportsRequest(null, input, COHERE));
        assertFalse(provider.supportsRequest(null, input, TITAN));
        var source = JSON.createObjectNode().putArray("embeddings");
        for (int j = 0; j < 2; j++) {
            var vector = source.addArray();
            for (int i = 0; i < 1024; i++) vector.add(0.25 + j);
        }
        var mapped = provider.embeddingsResponse(bytes("{\"embeddings\":" + source + "}"), input, COHERE);
        assertEquals(1, mapped.at("/data/1/index").intValue());
        assertEquals(1.25, mapped.at("/data/1/embedding/0").doubleValue());
        assertFalse(mapped.has("usage"));
        assertThrows(
                Failure.class,
                () -> provider.embeddingsResponse(
                        bytes("""
                {"embeddings":[[1],[2]]}
                """), input, COHERE));
    }

    @Test
    void incrementallyDecodesBinaryToolFramesAndRejectsCorruptionAndTruncation() throws Exception {
        var frames = List.of(
                event("messageStart", "{\"role\":\"assistant\"}"),
                event(
                        "contentBlockStart",
                        """
                        {"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"stream-id","name":"weather"}}}
                        """),
                event(
                        "contentBlockDelta",
                        """
                        {"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\\"city\\":"}}}
                        """),
                event(
                        "contentBlockDelta",
                        """
                        {"contentBlockIndex":0,"delta":{"toolUse":{"input":"\\"Paris\\"}"}}}
                        """),
                event("contentBlockStop", "{\"contentBlockIndex\":0}"),
                event("messageStop", "{\"stopReason\":\"tool_use\"}"),
                event("metadata", "{\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15}}"));
        var output = new ArrayList<ObjectNode>();
        var stream = provider.stream(MODEL, 4096);
        for (byte[] frame : frames) feedInSmallParts(stream, frame, output);
        stream.end(output::add);
        assertEquals("assistant", output.getFirst().at("/choices/0/delta/role").textValue());
        assertEquals(
                "stream-id",
                output.get(1).at("/choices/0/delta/tool_calls/0/id").textValue());
        assertEquals(
                "{\"city\":",
                output.get(2)
                        .at("/choices/0/delta/tool_calls/0/function/arguments")
                        .textValue());
        assertEquals("tool_calls", output.get(4).at("/choices/0/finish_reason").textValue());
        assertEquals(15, output.getLast().at("/usage/total_tokens").intValue());

        byte[] damaged = frames.getFirst().clone();
        damaged[damaged.length - 1] ^= 1;
        assertThrows(Failure.class, () -> provider.stream(MODEL, 4096).next(ByteBuffer.wrap(damaged)));
        damaged[8] ^= 1;
        assertThrows(Failure.class, () -> provider.stream(MODEL, 4096).next(ByteBuffer.wrap(damaged, 0, 12)));
        assertThrows(Failure.class, () -> provider.stream(MODEL, 32).next(ByteBuffer.wrap(frames.getFirst())));
        var partial = provider.stream(MODEL, 4096);
        assertNull(partial.next(ByteBuffer.wrap(frames.getFirst(), 0, 10)));
        assertThrows(Failure.class, () -> partial.end(output::add));
    }

    private static void feedInSmallParts(NativeLlmProvider.Stream stream, byte[] frame, ArrayList<ObjectNode> output) {
        for (int cursor = 0; cursor < frame.length; cursor += 11) {
            var part = ByteBuffer.wrap(frame, cursor, Math.min(11, frame.length - cursor));
            byte[] decoded = stream.next(part);
            assertFalse(part.hasRemaining());
            if (decoded != null) stream.accept(decoded, output::add);
        }
    }

    private static byte[] event(String type, String json) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var headers = new DataOutputStream(buffer)) {
            header(headers, ":message-type", "event");
            header(headers, ":event-type", type);
            header(headers, ":content-type", "application/json");
        }
        byte[] payload = bytes(json);
        var frame = ByteBuffer.allocate(16 + buffer.size() + payload.length);
        frame.putInt(frame.capacity()).putInt(buffer.size());
        frame.putInt(crc(frame.array(), frame.position()));
        frame.put(buffer.toByteArray()).put(payload);
        frame.putInt(crc(frame.array(), frame.position()));
        return frame.array();
    }

    private static void header(DataOutputStream output, String key, String value) throws Exception {
        output.writeByte(key.length());
        output.writeBytes(key);
        output.writeByte(7);
        output.writeShort(value.length());
        output.writeBytes(value);
    }

    private static int crc(byte[] bytes, int length) {
        var crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode chat(String value) {
        return OpenAiChatJson.request(bytes(value));
    }

    private static OpenAiEmbeddings.Request embedding(String value) {
        return OpenAiEmbeddings.request(bytes(value));
    }

    private static LlmRegistry.Model model(String upstream, LlmRegistry.Capability kind) {
        return new LlmRegistry.Model("alias-id", LlmRegistry.PLATFORM, "alias", "provider-id", upstream, true, 0, kind);
    }
}
