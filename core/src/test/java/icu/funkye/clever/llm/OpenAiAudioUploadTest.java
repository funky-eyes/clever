package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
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
                    request.upstream(target, "deployment-22"), Duration.ofSeconds(3), LIMIT, RequestAbortSignal.NONE);
            var wire = captured.remove();
            assertThat(wire.path()).isEqualTo("/prefix/v1/audio/transcriptions");
            assertThat(wire.contentType()).containsExactly(CONTENT_TYPE);
            assertThat(wire.authorization()).isNull();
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
        rejects(MODEL + FILE + text("stream", "True"), TRANSCRIPTION, 400);
        rejects(MODEL + FILE + text("stream", "true"), TRANSLATION, 400);
        rejects(MODEL + FILE + text("stream", "true") + text("stream", "false"), TRANSCRIPTION, 400);
        for (var format : List.of("text", "vtt", "srt", "verbose_json"))
            rejects(MODEL + FILE + text("stream", "true") + text("response_format", format), TRANSCRIPTION, 400);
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
    void requestsSseForStreamingTranscriptionsAndPreservesMultipartBytes() {
        var uri = URI.create("https://fixture.example/v1/audio/transcriptions");
        for (var format : List.of("json", "diarized_json")) {
            var form = MODEL + FILE + text("stream", "true") + text("response_format", format);
            var request = parse(form, TRANSCRIPTION).upstream(uri, "model-v2");
            assertThat(request.headers())
                    .containsEntry("accept", "text/event-stream")
                    .containsEntry("content-type", CONTENT_TYPE);
            assertThat(request.body()).isEqualTo(bytes((form + CLOSE).replace("voice-alias", "model-v2")));
        }
        assertThat(parse(MODEL + FILE + text("stream", "false"), TRANSCRIPTION)
                        .upstream(uri, "model-v2")
                        .headers())
                .containsEntry("accept", "application/json");
    }

    @Test
    void projectsOnlyTranscriptFieldsAndAccountsForFinalUsageOnce() {
        var stream = transcriptionStream("json");
        var delta =
                """
                {"type":"transcript.text.delta","delta":"東京","model":"private","logprobs":[
                {"token":"東","logprob":-0.1,"bytes":[230,157,177],"provider_private":true}]}
                """;
        assertThat(new String(stream.project(bytes(delta)), StandardCharsets.UTF_8))
                .contains("東京", "\"token\":\"東\"", "\"logprob\":-0.1", "\"bytes\":[230,157,177]")
                .doesNotContain("private");
        assertThat(stream.counts()).isNull();
        var completed = bytes(
                """
                {"type":"transcript.text.done","text":"東京","usage":{"type":"tokens","input_tokens":10,
                "output_tokens":3,"total_tokens":13,"input_token_details":{"audio_tokens":8,"text_tokens":2}}}
                """);
        assertThat(new String(stream.project(completed), StandardCharsets.UTF_8))
                .contains("\"total_tokens\":13", "\"audio_tokens\":8", "\"text_tokens\":2");
        assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(10, 3, null, 13));
        assertThatThrownBy(() -> stream.project(completed)).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> stream.end(true)).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(stream.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);

        var diarized = transcriptionStream("diarized_json");
        assertThat(new String(
                        diarized.project(
                                bytes(
                                        """
                {"type":"transcript.text.delta","segment_id":"seg_0","delta":"hello"}
                """)),
                        StandardCharsets.UTF_8))
                .contains("\"segment_id\":\"seg_0\"");
        var segment =
                """
                {"type":"transcript.text.segment","id":"seg_0","speaker":"A","start":0.5,"end":1.1,
                "text":"hello","secret":"private"}
                """;
        assertThat(new String(diarized.project(bytes(segment)), StandardCharsets.UTF_8))
                .contains("\"speaker\":\"A\"", "\"start\":0.5", "\"end\":1.1", "\"text\":\"hello\"")
                .doesNotContain("secret", "private");
        assertThat(new String(
                        diarized.project(
                                bytes(
                                        """
                {"type":"transcript.text.done","text":"hello","usage":{"type":"duration","seconds":2}}
                """)),
                        StandardCharsets.UTF_8))
                .contains("\"seconds\":2");
        assertThat(diarized.counts()).isNull();
        assertThat(diarized.end(false)).isEmpty();
        assertThatThrownBy(() -> transcriptionStream("json").project(bytes(segment)))
                .isInstanceOf(OpenAiApi.Failure.class);
        for (var invalid : List.of(
                segment.replace("\"seg_0\"", "0"),
                segment.replace("\"A\"", "null"),
                segment.replace("\"hello\"", "[]"),
                segment.replace("0.5", "-1"),
                segment.replace("1.1", "false"),
                segment.replace("1.1", "0.1"))) {
            assertThatThrownBy(() -> transcriptionStream("diarized_json").project(bytes(invalid)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void projectsOnlyOneStrictUtf8ObjectForShortAndLongTranscriptEvents() {
        for (String text : List.of("東京🦊", "東京🦊".repeat(500))) {
            String delta = "{\"delta\":\"" + text + "\",\"type\":\"transcript.text.delta\",\"secret\":\"private\"}";
            var expected = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("type", "transcript.text.delta")
                    .put("delta", text);
            assertThat(transcriptionStream("json").project(bytes(delta)))
                    .isEqualTo(OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(expected)));
            byte[] malformed = bytes(delta);
            malformed[10] = (byte) 0xff; // Inside the first multibyte character.
            for (byte[] invalid : List.of(
                    malformed,
                    bytes("\uFEFF" + delta),
                    delta.getBytes(StandardCharsets.UTF_16),
                    delta.getBytes(StandardCharsets.UTF_16LE),
                    bytes("[" + delta + "]"),
                    bytes(delta + "{}"),
                    bytes(delta.replace("\"secret\"", "\"delta\"")))) {
                assertThatThrownBy(() -> transcriptionStream("json").project(invalid))
                        .isInstanceOf(OpenAiApi.Failure.class);
            }
        }
    }

    @Test
    void rejectsMalformedOrUnfinishedTranscriptsAndEnforcesTotalStreamLimit() {
        for (String invalid : List.of(
                "[DONE]",
                "{",
                "{\"type\":\"transcript.text.delta\",\"error\":{},\"delta\":\"bad\"}",
                "{\"type\":\"unknown\"}",
                "{\"type\":\"transcript.text.delta\",\"delta\":4}",
                "{\"type\":\"transcript.text.delta\",\"delta\":\"ok\",\"delta\":\"bad\"}",
                "{\"type\":\"transcript.text.delta\",\"delta\":\"a\",\"segment_id\":false}",
                "{\"type\":\"transcript.text.done\",\"text\":null}",
                "{\"type\":\"transcript.text.done\",\"text\":\"ok\",\"logprobs\":{}}",
                "{\"type\":\"transcript.text.delta\",\"delta\":\"a\",\"logprobs\":[42]}")) {
            assertThatThrownBy(() -> transcriptionStream("json").project(bytes(invalid)))
                    .as(invalid)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var stream = transcriptionStream("json");
        stream.readBatch(ByteBuffer.allocate(LIMIT - 1));
        stream.readBatch(ByteBuffer.allocate(1));
        assertThatThrownBy(() -> stream.readBatch(ByteBuffer.allocate(1))).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> stream.end(false)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void onlyOneUnambiguousPositiveMillisecondReportCanSettleAnUpload() {
        var json = parse(MODEL + FILE, TRANSCRIPTION);
        var verbose = parse(MODEL + FILE + text("response_format", "verbose_json"), TRANSLATION);
        var plain = parse(MODEL + FILE + text("response_format", "text"), TRANSCRIPTION);
        assertThat(plain.response(response("text/plain", bytes("duration: 12.3")), true)
                        .audioDurationMillis())
                .isNull();
        String typed = "{\"type\":\"duration\",\"seconds\":2.75}";
        var twoSeconds = uploadJson("\"usage\":" + typed);
        assertThat(json.response(twoSeconds).audioDurationMillis()).isNull();
        assertThat(json.response(twoSeconds, false).audioDurationMillis()).isNull();
        assertThat(json.response(twoSeconds, true).audioDurationMillis()).isEqualTo(2750L);
        assertThat(json.response(uploadJson("\"duration\":2.75"), true).audioDurationMillis())
                .isNull();
        assertThat(verbose.response(uploadJson("\"duration\":2.7500"), true).audioDurationMillis())
                .isEqualTo(2750L);
        assertThat(verbose.response(uploadJson("\"duration\":1e-3"), true).audioDurationMillis())
                .isEqualTo(1L);
        assertThat(verbose.response(uploadJson("\"duration\":999999999.999"), true)
                        .audioDurationMillis())
                .isEqualTo(999_999_999_999L);
        assertThat(json.response(uploadJson("\"usage\":" + typed + ",\"duration\":2.75000"), true)
                        .audioDurationMillis())
                .isEqualTo(2750L);
        for (String invalid : List.of(
                "\"duration\":2.75,\"usage\":null",
                "\"duration\":2.75,\"usage\":{}",
                "\"duration\":2.75,\"usage\":{\"seconds\":2.75}",
                "\"usage\":{\"type\":\"duration\"}",
                "\"usage\":{\"type\":\"duration\",\"milliseconds\":2750}",
                "\"usage\":{\"type\":\"duration\",\"seconds\":2.75,\"request_id\":\"private\"}",
                "\"usage\":{\"type\":\"duration\",\"seconds\":null}",
                "\"usage\":{\"type\":\"duration\",\"seconds\":\"2.75\"}",
                "\"usage\":{\"type\":\"duration\",\"seconds\":false}",
                "\"usage\":{\"type\":\"duration\",\"seconds\":-1}",
                "\"usage\":" + typed + ",\"duration\":2.75000000000000001",
                "\"usage\":" + typed + ",\"duration\":2.76",
                "\"usage\":" + typed.replace("2.75", "2.75000000000000001"),
                "\"duration\":0",
                "\"duration\":1000000000",
                "\"duration\":9999999999999999999",
                "\"duration\":1e-100",
                "\"duration\":2.7501",
                "\"duration\":0.0009")) {
            assertThat(verbose.response(uploadJson(invalid), true).audioDurationMillis())
                    .as(invalid)
                    .isNull();
        }
        var tokens = verbose.response(
                uploadJson(
                        """
                "duration":2.75,"usage":{"type":"tokens","input_tokens":7,"output_tokens":3,"total_tokens":10}
                """),
                true);
        assertThat(tokens.audioDurationMillis()).isNull();
        assertThat(tokens.counts()).isEqualTo(new LlmUsageStore.Counts(7, 3, null, 10));
        for (String error : List.of("null", "false", "{\"message\":\"private\"}"))
            assertThatThrownBy(() -> verbose.response(uploadJson("\"usage\":" + typed + ",\"error\":" + error), true))
                    .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ApacheLlmTransport.Response uploadJson(String properties) {
        return response("application/json", bytes("{\"text\":\"ok\"," + properties + "}"));
    }

    @Test
    void aTranscriptStreamOnlyMetersAnExplicitReportOnAValidDoneEvent() {
        var request = parse(MODEL + FILE + text("stream", "true"), TRANSCRIPTION);
        String delta =
                """
                {"type":"transcript.text.delta","delta":"ok","usage":{"type":"duration","seconds":15}}
                """;
        String end =
                """
                {"type":"transcript.text.done","text":"ok","usage":{"type":"duration","seconds":2.375}}
                """;
        var disabled = new OpenAiAudioUpload.Stream(request, LIMIT, null);
        disabled.project(bytes(end));
        assertThat(disabled.audioDurationMillis()).isNull();
        var valid = new OpenAiAudioUpload.Stream(request, LIMIT, null, true);
        valid.project(bytes(delta));
        assertThat(valid.audioDurationMillis()).isNull();
        valid.project(bytes(end));
        assertThat(valid.audioDurationMillis()).isEqualTo(2375L);
        assertThat(valid.counts()).isNull();
        assertThatThrownBy(() -> valid.project(bytes(end))).isInstanceOf(OpenAiApi.Failure.class);
        for (String value : List.of(
                end.replace("2.375", "2.37500000000000001"),
                end.replace("\"usage\":", "\"duration\":15,\"usage\":"),
                "{\"type\":\"transcript.text.done\",\"text\":\"ok\",\"duration\":2.375}")) {
            var unknown = new OpenAiAudioUpload.Stream(request, LIMIT, null, true);
            unknown.project(bytes(value));
            assertThat(unknown.audioDurationMillis()).isNull();
        }
        for (String field : List.of("\"error\":null,", "\"logprobs\":false,")) {
            var invalid = new OpenAiAudioUpload.Stream(request, LIMIT, null, true);
            assertThatThrownBy(() -> invalid.project(bytes("{" + field + end.substring(1))))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(invalid.audioDurationMillis()).isNull();
        }
    }

    private static OpenAiAudioUpload.Stream transcriptionStream(String format) {
        var request = parse(MODEL + FILE + text("stream", "true") + text("response_format", format), TRANSCRIPTION);
        return new OpenAiAudioUpload.Stream(request, LIMIT, null);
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

    @Test
    void rejectsMixedAudioError() {
        // A 200 that carries both transcript text and an error object is neither a transcript nor a relayed error.
        var mixed = response(
                "application/json",
                bytes(
                        """
                {"text":"partial","error":{"message":"private"},"usage":{"type":"tokens","input_tokens":7,"output_tokens":3,"total_tokens":10}}
                """));
        for (var operation : List.of(TRANSCRIPTION, TRANSLATION)) {
            var request = parse(MODEL + FILE, operation);
            assertThatThrownBy(() -> request.response(mixed))
                    .as(operation.name())
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure).hasMessageNotContaining("partial").hasMessageNotContaining("private");
                    });
        }
    }

    @Test
    void rejectsMalformedBufferedTranscripts() {
        // A buffered 200 must be one JSON object with textual text and no error member, null or otherwise.
        for (String body : List.of("[]", "{}", "{\"text\":123}", "{\"text\":\"partial\",\"error\":null}")) {
            var request = parse(MODEL + FILE, TRANSCRIPTION);
            assertThatThrownBy(() -> request.response(response("application/json", bytes(body))))
                    .as(body)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(502));
        }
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
