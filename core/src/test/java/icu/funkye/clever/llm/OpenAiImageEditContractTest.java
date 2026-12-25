package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpenAiImageEditContractTest {
    private static final String BOUNDARY = "fixture-9f765";
    private static final String CONTENT_TYPE = "multipart/form-data; boundary=\"" + BOUNDARY + "\"";
    private static final String PATH = "/v1/images/edits";
    private static final String PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1ZkAAAAASUVORK5CYII=";
    private static final byte[] PNG = Base64.getDecoder().decode(PNG_B64);
    private static final String RESPONSE =
            """
            {"created":17,"data":[{"b64_json":"%s","provider_private":"hidden"}],"output_format":"png",
            "usage":{"input_tokens":20,"output_tokens":5,"total_tokens":25,
            "input_tokens_details":{"text_tokens":2,"image_tokens":18}}}
            """
                    .formatted(PNG_B64);
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(4);

    @Test
    void preservesOrderedFilesMaskAndExactMultipartBytesThroughApacheHttp() throws Exception {
        byte[] second = PNG.clone();
        second[second.length - 1] ^= 1;
        byte[] mask = PNG.clone();
        mask[mask.length - 2] ^= 1;
        var firstImage = file("image[]", "front.png", "image/png", PNG);
        var secondImage = file("image[]", "side.png", "image/png", second);
        var maskFile = file("mask", "helper-mask.png", "image/png", mask);
        var rendered = new AtomicReference<Wire>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, exchange -> {
            try (exchange) {
                rendered.set(new Wire(
                        exchange.getRequestHeaders().get("Content-Type"),
                        exchange.getRequestHeaders().get("Authorization"),
                        exchange.getRequestBody().readAllBytes()));
                byte[] reply = bytes(RESPONSE);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, TIMEOUT)) {
            byte[] incoming = form(
                    firstImage,
                    text("prompt", "描く"),
                    text("model", "image-edit"),
                    secondImage,
                    maskFile,
                    text("output_format", "png"),
                    text("n", "1"),
                    text("stream", "false"),
                    text("input_fidelity", "high"));
            var parsed = OpenAiImageEdit.request(request(incoming, List.of(CONTENT_TYPE)), LIMIT);
            assertThat(parsed.alias()).isEqualTo("image-edit");
            URI target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PATH);
            var upstream = parsed.upstream(target, "provider/edit-v1");
            var response = transport.send(upstream, TIMEOUT, 4096, RequestAbortSignal.NONE);
            assertThat(response.statusCode()).isEqualTo(200);
            var wire = rendered.get();
            assertThat(wire.contentTypes()).containsExactly(CONTENT_TYPE);
            assertThat(wire.authorization()).isNull();
            assertThat(wire.body())
                    .isEqualTo(form(
                            firstImage,
                            text("prompt", "描く"),
                            text("model", "provider/edit-v1"),
                            secondImage,
                            maskFile,
                            text("output_format", "png"),
                            text("n", "1"),
                            text("stream", "false"),
                            text("input_fidelity", "high")));
            var result = parsed.response(response.body());
            assertThat(result.body().path("data").get(0).path("b64_json").asText())
                    .isEqualTo(PNG_B64);
            assertThat(result.body().toString()).doesNotContain("provider_private", "hidden", "provider-secret");
            assertThat(result.counts()).isEqualTo(new LlmUsageStore.Counts(20, 5, null, 25));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requiresOneModelPromptAndTypedFilesWithStrictMultipartLimits() {
        var model = text("model", "image-edit");
        var prompt = text("prompt", "draw");
        var image = file("image", "first.png", "image/png", PNG);
        var imageArray = file("image[]", "second.png", "image/png", PNG);
        var mask = file("mask", "mask.png", "image/png", PNG);

        for (byte[] invalid : List.of(
                form(model, prompt),
                form(model, image),
                form(prompt, image),
                form(model, prompt, model, image),
                form(model, prompt, image, imageArray),
                form(model, prompt, image, image, image, image, image),
                form(model, prompt, image, mask, mask),
                form(model, prompt, file("image", "bad.png", "image/png", bytes("not an image"))),
                form(model, prompt, file("image", "looks.png", "image/jpeg", PNG)),
                form(model, prompt, image, file("mask", "bad.jpeg", "image/jpeg", PNG)),
                form(model, prompt, text("image", "https://example.test/example.png")),
                form(model, prompt, image, text("stream", "true")),
                form(model, prompt, image, text("partial_images", "1")),
                form(model, prompt, image, text("n", "2")),
                form(model, prompt, image, text("output_format", "gif")),
                form(model, prompt, image, text("input_fidelity", "unknown")),
                form(model, prompt, image, text("output_compression", "+10")),
                form(model, prompt, image, text("output_compression", "101"), text("output_format", "webp")),
                form(model, text("prompt", "x".repeat(32_001)), image))) {
            failure(invalid, List.of(CONTENT_TYPE), LIMIT, 400);
        }
        byte[] body = form(model, prompt, image);
        failure(body, List.of(CONTENT_TYPE, CONTENT_TYPE), LIMIT, 415);
        failure(body, List.of("application/json"), LIMIT, 415);
        failure(body, List.of("multipart/form-data; boundary=not-matching"), LIMIT, 400);
        failure(java.util.Arrays.copyOf(body, body.length - 8), List.of(CONTENT_TYPE), LIMIT, 400);
        failure(body, List.of(CONTENT_TYPE), body.length - 1, 413);
        var oversized = file("image", "large.png", "image/png", java.util.Arrays.copyOf(PNG, 4 * 1024 * 1024 + 1));
        failure(form(model, prompt, oversized), List.of(CONTENT_TYPE), LIMIT, 413);
        var atLimit = OpenAiImageEdit.request(request(body, List.of(CONTENT_TYPE)), body.length);
        var exception = assertThrows(
                OpenAiApi.Failure.class,
                () -> atLimit.upstream(URI.create("https://provider.example/v1/images/edits"), "longer-model"));
        assertThat(exception.status).isEqualTo(413);
    }

    @Test
    void enforcesRequestedImageFormatAndKeepsMalformedProviderOutputSanitized() {
        var input = OpenAiImageEdit.request(
                request(
                        form(
                                text("model", "image-edit"),
                                text("prompt", "draw"),
                                text("output_format", "webp"),
                                text("output_compression", "70"),
                                file("image", "source.png", "image/png", PNG)),
                        List.of(CONTENT_TYPE)),
                LIMIT);
        var failure = assertThrows(OpenAiApi.Failure.class, () -> input.response(bytes(RESPONSE)));
        assertThat(failure.status).isEqualTo(502);
        assertThat(failure.code).isEqualTo("upstream_error");
        assertThat(failure.getMessage()).doesNotContain(PNG_B64, "provider_private", "hidden");
    }

    @Test
    void rejectsMixedImageError() {
        // Default PNG edit: no output_format or output_compression, so the reply is judged as plain JSON.
        var input = OpenAiImageEdit.request(
                request(
                        form(
                                text("model", "image-edit"),
                                text("prompt", "draw"),
                                file("image", "source.png", "image/png", PNG)),
                        List.of(CONTENT_TYPE)),
                LIMIT);
        var accepted = input.response(bytes(RESPONSE));
        assertThat(accepted.body().path("data").get(0).path("b64_json").asText())
                .isEqualTo(PNG_B64);
        // A top-level error object alongside otherwise valid fields is not a successful image.
        var mixed = RESPONSE.replaceFirst("\\{", "{\"error\":{\"message\":\"private-diagnostic\"},");
        var failure = assertThrows(OpenAiApi.Failure.class, () -> input.response(bytes(mixed)));
        assertThat(failure.status).isEqualTo(502);
        assertThat(failure.code).isEqualTo("upstream_error");
        assertThat(failure.getMessage()).doesNotContain("private-diagnostic", PNG_B64);
        // A document that is not an object, or one without a creation timestamp, is rejected the same way.
        for (String malformed : List.of("[]", "{}")) {
            var rejected = assertThrows(OpenAiApi.Failure.class, () -> input.response(bytes(malformed)));
            assertThat(rejected.status).as(malformed).isEqualTo(502);
        }
    }

    private static void failure(byte[] body, List<String> types, int maxBytes, int status) {
        var failure =
                assertThrows(OpenAiApi.Failure.class, () -> OpenAiImageEdit.request(request(body, types), maxBytes));
        assertThat(failure.status).isEqualTo(status);
    }

    private static GatewayRequest request(byte[] body, List<String> types) {
        return new GatewayRequest("POST", PATH, null, Map.of("content-type", types), body, null);
    }

    private static byte[] form(Part... parts) {
        var wire = new ByteArrayOutputStream();
        for (var part : parts) {
            wire.writeBytes(bytes("--" + BOUNDARY + "\r\n" + part.disposition() + "\r\n"));
            if (part.type() != null) wire.writeBytes(bytes("Content-Type: " + part.type() + "\r\n"));
            wire.writeBytes(bytes("\r\n"));
            wire.writeBytes(part.bytes());
            wire.writeBytes(bytes("\r\n"));
        }
        wire.writeBytes(bytes("--" + BOUNDARY + "--\r\n"));
        return wire.toByteArray();
    }

    private static Part file(String name, String filename, String type, byte[] body) {
        return new Part(
                "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"", type, body);
    }

    private static Part text(String name, String value) {
        return new Part("Content-Disposition: form-data; name=\"" + name + "\"", null, bytes(value));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private record Part(String disposition, String type, byte[] bytes) {}

    private record Wire(List<String> contentTypes, List<String> authorization, byte[] body) {}
}
