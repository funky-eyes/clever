package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import static icu.funkye.clever.llm.OpenAiAudioUpload.Operation.TRANSCRIPTION;
import static icu.funkye.clever.llm.OpenAiAudioUpload.Operation.TRANSLATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiAudioUploadTest {
    private static final String BOUNDARY = "upper--audio-123";
    private static final String CONTENT_TYPE = "Multipart/Form-Data; boundary=\"" + BOUNDARY + "\"";
    private static final String OPEN = "--" + BOUNDARY + "\r\n";
    private static final String CLOSE = "--" + BOUNDARY + "--\r\n";
    private static final String WAV = "RIFF\0\0\0\0WAVE\0\1聲\r\n\0";
    private static final String MODEL = text("model", "voice-alias");
    private static final String FILE = file("sample é.wav", "Audio/WAV; version=\"1\"", WAV);
    private static final int LIMIT = 8192;

    @Test
    void apacheSendsExactMultipartMetadataAndBytesWhileReplacingOnlyModelValue() throws Exception {
        var captured = new LinkedBlockingQueue<Wire>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/prefix/v1/audio/transcriptions", exchange -> {
            try (exchange) {
                captured.add(new Wire(
                        exchange.getRequestURI().getRawPath(),
                                exchange.getRequestHeaders().get("Content-Type"),
                        exchange.getRequestHeaders().get("Authorization"),
                                exchange.getRequestHeaders().get("Accept"),
                        exchange.getRequestHeaders().get("X-Caller-Private"),
                                exchange.getRequestBody().readAllBytes()));
                byte[] response = bytes(
                        """
                        {"text":"café","duration":1.25,"segments":[],"usage":{"type":"tokens","input_tokens":7,
                        "output_tokens":3,"total_tokens":10},"private_internal":"unavailable"}
                        """);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        upstream.start();
        try (var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3))) {
            String body = MODEL
                    + text("language", "fr")
                    + text("response_format", "verbose_json")
                    + text("timestamp_granularities[]", "word")
                    + text("timestamp_granularities[]", "segment")
                    + FILE
                    + CLOSE;
            var request = OpenAiAudioUpload.request(request(bytes(body)), TRANSCRIPTION, LIMIT);
            assertThat(request.alias()).isEqualTo("voice-alias");
            assertThat(request.operation().path()).isEqualTo("audio/transcriptions");
            var target = URI.create(
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/prefix/v1/audio/transcriptions");
            var upstreamResponse = transport.send(
                    request.upstream(target, "deployment-22", "upstream-only"),
                    Duration.ofSeconds(3),
                    LIMIT,
                    RequestAbortSignal.NONE);
            var wire = captured.remove();
            assertThat(wire.path()).isEqualTo("/prefix/v1/audio/transcriptions");
            assertThat(wire.contentType()).containsExactly(CONTENT_TYPE);
            assertThat(wire.authorization()).containsExactly("Bearer upstream-only");
            assertThat(wire.accept()).containsExactly("application/json");
            assertThat(wire.callerPrivate()).isNull();
            assertThat(wire.body()).isEqualTo(bytes(body.replace("\r\nvoice-alias\r\n", "\r\ndeployment-22\r\n")));
            var accepted = request.response(upstreamResponse);
            assertThat(accepted.counts()).isEqualTo(new LlmUsageStore.Counts(7, 3, null, 10, null));
            var json = OpenAiChatJson.object(accepted.response().body());
            assertThat(json.path("text").asText()).isEqualTo("café");
            assertThat(json.path("duration").doubleValue()).isEqualTo(1.25);
            assertThat(json.has("private_internal")).isFalse();
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void acceptsCommonAudioSignaturesAndRejectsMismatchedOrUnexpectedFields() {
        parse(MODEL + FILE, TRANSCRIPTION);
        parse(MODEL + file("sample.mp3", "audio/mpeg", "ID3\3\0\0\0\0\0\0audio-bytes"), TRANSLATION);
        parse(MODEL + file("sample.flac", "application/octet-stream", "fLaC audio-bytes"), TRANSCRIPTION);
        parse(MODEL + file("sample.m4a", "audio/mp4", "\0\0\0\u0010ftypisomnone"), TRANSCRIPTION);
        parse(MODEL + file("sample", "audio/wav", WAV), TRANSCRIPTION);
        parse(
                MODEL
                        + FILE
                        + text("chunking_strategy[type]", "server_vad")
                        + text("chunking_strategy[threshold]", "0.4")
                        + text("include[]", "logprobs"),
                TRANSCRIPTION);

        rejects(MODEL + MODEL + FILE, TRANSCRIPTION, 400);
        rejects(MODEL + FILE + FILE, TRANSCRIPTION, 400);
        rejects(MODEL + FILE + text("arbitrary", "private"), TRANSCRIPTION, 400);
        rejects(MODEL + FILE + text("stream", "true"), TRANSCRIPTION, 400);
        rejects(MODEL + FILE + text("language", "fr"), TRANSLATION, 400);
        rejects(MODEL + FILE + text("response_format", "diarized_json"), TRANSLATION, 400);
        rejects(
                MODEL + FILE + text("chunking_strategy", "auto") + text("chunking_strategy[type]", "server_vad"),
                TRANSCRIPTION,
                400);
        rejects(MODEL + FILE + text("temperature", "Infinity"), TRANSCRIPTION, 400);
        rejects(MODEL + FILE + text("timestamp_granularities[]", "word"), TRANSCRIPTION, 400);
        rejects(MODEL + file("unsafe.wav", "audio/wav", "<html>bad</html>"), TRANSCRIPTION, 415);
        rejects(MODEL + file("mismatch.mp3", "audio/mpeg", WAV), TRANSCRIPTION, 415);
        rejects(MODEL + file("format.wav", "audio/mpeg", WAV), TRANSCRIPTION, 415);
        rejects(MODEL + file("no.wav", "audio/wav", ""), TRANSLATION, 400);
    }

    @Test
    void preservesSubtitlesAndDurationWithoutInventingUsageTokens() {
        var translation = parse(MODEL + FILE + text("response_format", "srt"), TRANSLATION);
        byte[] subtitles = bytes("1\r\n00:00:00,000 --> 00:00:01,000\r\ntranslated\r\n");
        var projected = translation.response(response("text/plain; charset=utf-8", subtitles));
        assertThat(projected.response().body()).isEqualTo(subtitles);
        assertThat(projected.response().headers()).containsEntry("content-type", "application/x-subrip; charset=utf-8");
        assertThat(projected.counts()).isNull();
        assertThatThrownBy(() -> translation.response(response("text/html", subtitles)))
                .isInstanceOf(OpenAiApi.Failure.class);

        var verbose = parse(MODEL + FILE + text("response_format", "verbose_json"), TRANSCRIPTION);
        var duration = verbose.response(
                response(
                        "application/json",
                        bytes(
                                """
                {"text":"hello","duration":1.25,"usage":{"type":"duration","seconds":2}}
                """)));
        assertThat(duration.counts()).isNull();
        var json = OpenAiChatJson.object(duration.response().body());
        assertThat(json.path("duration").doubleValue()).isEqualTo(1.25);
        assertThat(json.path("usage").path("seconds").intValue()).isEqualTo(2);
        var invalidTokens = verbose.response(
                response(
                        "application/json",
                        bytes(
                                """
                {"text":"hello","usage":{"type":"tokens","input_tokens":7,"output_tokens":3,"total_tokens":100}}
                """)));
        assertThat(invalidTokens.counts()).isNull();
        assertThat(OpenAiChatJson.object(invalidTokens.response().body()).has("usage"))
                .isFalse();
        assertThatThrownBy(() -> verbose.response(response(
                        "application/json",
                        bytes("""
                {"text":"hello","duration":-0.1}
                """))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static OpenAiAudioUpload.Request parse(String body, OpenAiAudioUpload.Operation operation) {
        return OpenAiAudioUpload.request(request(bytes(body + CLOSE)), operation, LIMIT);
    }

    private static void rejects(String body, OpenAiAudioUpload.Operation operation, int status) {
        assertThatThrownBy(() -> parse(body, operation))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(status));
    }

    private static GatewayRequest request(byte[] bytes) {
        return new GatewayRequest(
                "POST",
                "/v1/audio/transcriptions",
                "",
                Map.of("content-type", List.of(CONTENT_TYPE), "x-caller-private", List.of("should-not-leak")),
                bytes,
                null);
    }

    private static ApacheLlmTransport.Response response(String mime, byte[] bytes) {
        return new ApacheLlmTransport.Response(
                200, HttpHeaders.of(Map.of("content-type", List.of(mime)), (k, v) -> true), bytes);
    }

    private static String text(String name, String value) {
        return OPEN + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private static String file(String filename, String mime, String value) {
        return OPEN + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\nContent-Type: "
                + mime + "\r\n\r\n" + value + "\r\n";
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private record Wire(
            String path,
            List<String> contentType,
            List<String> authorization,
            List<String> accept,
            List<String> callerPrivate,
            byte[] body) {}
}
