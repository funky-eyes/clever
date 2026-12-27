package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** OpenAI-compatible audio uploads with buffered results or streaming transcriptions. */
final class OpenAiAudioUpload {
    static final int MAX_UPLOAD_BYTES = 25 * 1024 * 1024;

    enum Operation {
        TRANSCRIPTION("audio/transcriptions"),
        TRANSLATION("audio/translations");

        private final String path;

        Operation(String path) {
            this.path = path;
        }

        String path() {
            return path;
        }
    }

    private enum Format {
        JSON("application/json"),
        VERBOSE_JSON("application/json"),
        DIARIZED_JSON("application/json"),
        TEXT("text/plain"),
        SRT("application/x-subrip"),
        VTT("text/vtt");

        private final String mime;

        Format(String mime) {
            this.mime = mime;
        }

        boolean json() {
            return "application/json".equals(mime);
        }
    }

    private static final Pattern LANGUAGE = Pattern.compile("[A-Za-z]{2}");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final Set<String> OPTIONS = Set.of("prompt", "response_format", "temperature");
    private static final Set<String> TRANSCRIPTION_OPTIONS = Set.of(
            "language",
            "stream",
            "timestamp_granularities[]",
            "include[]",
            "chunking_strategy",
            "chunking_strategy[type]",
            "chunking_strategy[threshold]",
            "chunking_strategy[prefix_padding_ms]",
            "chunking_strategy[silence_duration_ms]");
    private static final Set<String> CHUNKING_STRATEGY_VAD_OPTIONS = Set.of(
            "chunking_strategy[type]",
            "chunking_strategy[threshold]",
            "chunking_strategy[prefix_padding_ms]",
            "chunking_strategy[silence_duration_ms]");
    private static final Map<String, AudioFormat> FILE_EXTENSIONS = Map.of(
            "flac",
            AudioFormat.FLAC,
            "mp3",
            AudioFormat.MPEG,
            "mpg",
            AudioFormat.MPEG,
            "mpeg",
            AudioFormat.MPEG,
            "mpga",
            AudioFormat.MPEG,
            "mp4",
            AudioFormat.MP4,
            "m4a",
            AudioFormat.MP4,
            "ogg",
            AudioFormat.OGG,
            "wav",
            AudioFormat.WAV,
            "webm",
            AudioFormat.WEBM);
    private static final Map<String, AudioFormat> FILE_MEDIA = Map.ofEntries(
            Map.entry("audio/flac", AudioFormat.FLAC),
            Map.entry("audio/x-flac", AudioFormat.FLAC),
            Map.entry("audio/mpeg", AudioFormat.MPEG),
            Map.entry("audio/mp3", AudioFormat.MPEG),
            Map.entry("video/mpeg", AudioFormat.MPEG),
            Map.entry("audio/mp4", AudioFormat.MP4),
            Map.entry("video/mp4", AudioFormat.MP4),
            Map.entry("audio/m4a", AudioFormat.MP4),
            Map.entry("audio/x-m4a", AudioFormat.MP4),
            Map.entry("audio/ogg", AudioFormat.OGG),
            Map.entry("application/ogg", AudioFormat.OGG),
            Map.entry("audio/wav", AudioFormat.WAV),
            Map.entry("audio/x-wav", AudioFormat.WAV),
            Map.entry("audio/vnd.wave", AudioFormat.WAV),
            Map.entry("audio/wave", AudioFormat.WAV),
            Map.entry("audio/webm", AudioFormat.WEBM),
            Map.entry("video/webm", AudioFormat.WEBM));

    private enum AudioFormat {
        WAV,
        MPEG,
        FLAC,
        MP4,
        OGG,
        WEBM
    }

    record Request(
            String alias,
            Operation operation,
            Format format,
            boolean stream,
            LlmMultipartForm form,
            LlmMultipartForm.Part model,
            int maxBytes) {
        ApacheLlmTransport.Request upstream(URI target, String providerModel) {
            return new ApacheLlmTransport.Request(
                    target,
                    Map.of("content-type", form.contentType(), "accept", stream ? "text/event-stream" : format.mime),
                    form.replaceText(model, providerModel, maxBytes),
                    form.entityType());
        }

        Result response(ApacheLlmTransport.Response upstream) {
            return response(upstream, false);
        }

        Result response(ApacheLlmTransport.Response upstream, boolean meterDuration) {
            var types = upstream.headers().allValues("content-type");
            if (types.size() != 1) throw Failure.provider();
            String type = LlmMultipartForm.mediaTypeName(types.getFirst());
            if (type == null) throw Failure.provider();
            if (format.json()) {
                if (!format.mime.equals(type)) throw Failure.provider();
                return jsonResponse(upstream.body(), meterDuration, format == Format.VERBOSE_JSON);
            }
            if (!format.mime.equals(type) && !"text/plain".equals(type)) throw Failure.provider();
            validateUtf8(upstream.body());
            var response = new GatewayResponse(
                    200,
                    Map.of(
                            "content-type",
                            format.mime + "; charset=utf-8",
                            "x-content-type-options",
                            "nosniff",
                            "cache-control",
                            "no-store",
                            "pragma",
                            "no-cache"),
                    upstream.body());
            return new Result(response, null, null);
        }
    }

    record Result(GatewayResponse response, LlmUsageStore.Counts counts, Long audioDurationMillis) {}

    private OpenAiAudioUpload() {}

    static Request request(GatewayRequest request, Operation operation, int maxBytes) {
        int limit = Math.min(maxBytes, MAX_UPLOAD_BYTES);
        var form = LlmMultipartForm.parse(request.body(), request.headerValues("content-type"), limit);
        LlmMultipartForm.Part model = null;
        LlmMultipartForm.Part file = null;
        var fields = new HashSet<String>();
        var granularities = new HashSet<String>();
        var chunking = new HashSet<String>();
        Format format = Format.JSON;
        boolean stream = false;
        for (var part : form.parts()) {
            String name = part.name();
            if ("timestamp_granularities[]".equals(name) && operation == Operation.TRANSCRIPTION) {
                String value = form.text(part, 16);
                if (!("word".equals(value) || "segment".equals(value)) || !granularities.add(value))
                    throw Failure.invalid(null, "Invalid timestamp granularities.");
                continue;
            }
            if (!fields.add(name)) throw Failure.invalid(null, "Duplicate multipart field.");
            switch (name) {
                case "model" -> model = part;
                case "file" -> file = part;
                default -> {
                    if (!OPTIONS.contains(name)
                            && !(operation == Operation.TRANSCRIPTION && TRANSCRIPTION_OPTIONS.contains(name)))
                        throw Failure.invalid(null, "Unsupported audio upload field.");
                    String value = form.text(part, "prompt".equals(name) ? 16_384 : 64);
                    if ("response_format".equals(name)) format = format(value, operation);
                    else if (name.startsWith("chunking_strategy")) {
                        validateChunking(name, value);
                        chunking.add(name);
                    } else {
                        validateOption(name, value);
                        if ("stream".equals(name)) stream = "true".equals(value);
                    }
                }
            }
        }
        if (model == null) throw Failure.invalid("model", "Expected a model alias.");
        String alias = form.text(model, 512);
        if (alias.isBlank() || alias.length() > 128 || alias.codePoints().anyMatch(Character::isISOControl))
            throw Failure.invalid("model", "Expected a model alias.");
        if (file == null || file.filename() == null || file.size() == 0)
            throw Failure.invalid("file", "Expected one nonempty audio file.");
        validateAudio(form, file);
        if (!granularities.isEmpty() && format != Format.VERBOSE_JSON)
            throw Failure.invalid("response_format", "Timestamp granularities require verbose_json.");
        if (fields.contains("include[]") && format != Format.JSON)
            throw Failure.invalid("response_format", "Log probabilities require json.");
        if (chunking.size() > 1 && chunking.contains("chunking_strategy")
                || !chunking.isEmpty()
                        && !(chunking.contains("chunking_strategy") || chunking.contains("chunking_strategy[type]")))
            throw Failure.invalid("chunking_strategy", "Expected auto or one server_vad configuration.");
        if (stream && format != Format.JSON && format != Format.DIARIZED_JSON)
            throw Failure.invalid("response_format", "Streaming transcription requires json or diarized_json.");
        return new Request(alias, operation, format, stream, form, model, limit);
    }

    private static Format format(String value, Operation operation) {
        return switch (value) {
            case "json" -> Format.JSON;
            case "text" -> Format.TEXT;
            case "srt" -> Format.SRT;
            case "vtt" -> Format.VTT;
            case "verbose_json" -> Format.VERBOSE_JSON;
            case "diarized_json" -> {
                if (operation != Operation.TRANSCRIPTION)
                    throw Failure.invalid("response_format", "Unsupported audio response format.");
                yield Format.DIARIZED_JSON;
            }
            default -> throw Failure.invalid("response_format", "Unsupported audio response format.");
        };
    }

    private static void validateOption(String name, String value) {
        boolean valid =
                switch (name) {
                    case "temperature" -> inRange(value, 0, 1);
                    case "language" -> LANGUAGE.matcher(value).matches();
                    case "stream" -> "false".equals(value) || "true".equals(value);
                    case "include[]" -> "logprobs".equals(value);
                    default -> value.indexOf(0) < 0;
                };
        if (!valid) throw Failure.invalid(name, "Invalid audio upload option.");
    }

    private static void validateChunking(String name, String value) {
        boolean valid =
                switch (name) {
                    case "chunking_strategy" -> "auto".equals(value);
                    case "chunking_strategy[type]" -> "server_vad".equals(value);
                    case "chunking_strategy[threshold]" -> inRange(value, 0, 1);
                    default ->
                        CHUNKING_STRATEGY_VAD_OPTIONS.contains(name)
                                && value.length() <= 9
                                && value.chars().allMatch(ch -> ch >= '0' && ch <= '9');
                };
        if (!valid || value.isEmpty()) throw Failure.invalid("chunking_strategy", "Invalid audio chunking option.");
    }

    private static boolean inRange(String value, double min, double max) {
        if (!DECIMAL.matcher(value).matches()) return false;
        double number = Double.parseDouble(value);
        return number >= min && number <= max;
    }

    private static void validateAudio(LlmMultipartForm form, LlmMultipartForm.Part file) {
        String filename = file.filename();
        int dot = filename.lastIndexOf('.');
        AudioFormat named =
                dot < 0 ? null : FILE_EXTENSIONS.get(filename.substring(dot + 1).toLowerCase(Locale.ROOT));
        String mime = file.contentType();
        AudioFormat declared = mime == null ? null : FILE_MEDIA.get(mime);
        var prefix = form.prefix(file, 256);
        if ((mime != null && declared == null && !"application/octet-stream".equals(mime))
                || (named != null && declared != null && named != declared)
                || !matches(named != null ? named : declared, prefix, file.size())) {
            throw new Failure(
                    415,
                    "invalid_request_error",
                    "unsupported_media_type",
                    "file",
                    "Unsupported audio format or mismatched file metadata.");
        }
    }

    private static boolean matches(AudioFormat format, byte[] bytes, int fileSize) {
        return switch (format) {
            case WAV ->
                bytes.length >= 12
                        && signature(bytes, 8, "WAVE")
                        && (signature(bytes, 0, "RIFF") || signature(bytes, 0, "RIFX") || signature(bytes, 0, "RF64"));
            case MPEG ->
                bytes.length >= 4
                        && ((bytes.length >= 10 && signature(bytes, 0, "ID3"))
                                || signature(bytes, 0, "\0\0\1\u00ba")
                                || ((bytes[0] & 255) == 255 && (bytes[1] & 0xe6) >= 0xe2 && (bytes[1] & 0x18) != 8));
            case FLAC -> bytes.length >= 4 && signature(bytes, 0, "fLaC");
            case MP4 -> bytes.length >= 12 && signature(bytes, 4, "ftyp") && mp4BoxFits(bytes, fileSize);
            case OGG -> bytes.length >= 27 && signature(bytes, 0, "OggS") && bytes[4] == 0;
            case WEBM -> bytes.length >= 8 && signature(bytes, 0, "\u001aE\u00df\u00a3") && webmDocType(bytes);
            case null -> false;
        };
    }

    private static boolean mp4BoxFits(byte[] bytes, int fileSize) {
        long size = (bytes[0] & 255L) << 24 | (bytes[1] & 255L) << 16 | (bytes[2] & 255L) << 8 | bytes[3] & 255L;
        return size >= 12 && size <= fileSize;
    }

    private static boolean webmDocType(byte[] bytes) {
        for (int i = 4; i + 7 <= bytes.length; i++) {
            if (signature(bytes, i, "B\u0082\u0084webm")) return true;
        }
        return false;
    }

    private static boolean signature(byte[] bytes, int offset, String expected) {
        if (offset + expected.length() > bytes.length) return false;
        for (int i = 0; i < expected.length(); i++) {
            if ((bytes[offset + i] & 255) != expected.charAt(i)) return false;
        }
        return true;
    }

    private static Result jsonResponse(byte[] bytes, boolean meterDuration, boolean verbose) {
        var source = meterDuration ? OpenAiChatJson.requestObject(bytes) : OpenAiChatJson.object(bytes);
        // A document that also carries an error object is not a transcript, even if it has text and usage.
        if (source == null || source.has("error") || !source.path("text").isTextual()) throw Failure.provider();
        var target = OpenAiChatJson.JSON.createObjectNode().set("text", source.get("text"));
        for (String key : List.of("task", "language", "duration", "words", "segments", "logprobs")) {
            if (!source.has(key)) continue;
            JsonNode value = source.get(key);
            boolean valid =
                    switch (key) {
                        case "task", "language" -> value.isTextual();
                        case "duration" -> duration(value);
                        default -> value.isArray();
                    };
            if (!valid) throw Failure.provider();
            target.set(key, value);
        }
        var counts = copyUsage(source.path("usage"), target);
        Long millis = meterDuration ? reportedMillis(source, verbose) : null;
        return new Result(OpenAiApi.json(200, target), counts, millis);
    }

    // A container header, an untyped seconds field and a token report are not duration receipts.
    private static Long reportedMillis(ObjectNode source, boolean verbose) {
        var usage = source.get("usage");
        if (usage == null) return verbose ? milliseconds(source.path("duration")) : null;
        if (!OpenAiChatJson.textEquals(usage.path("type"), "duration") || usage.size() != 2) return null;
        Long millis = milliseconds(usage.path("seconds"));
        if (millis == null || source.has("duration") && !millis.equals(milliseconds(source.get("duration"))))
            return null;
        return millis;
    }

    private static Long milliseconds(JsonNode value) {
        if (!value.isNumber()) return null;
        // Read decimal seconds losslessly. Bound the scale before moving the decimal point.
        var seconds = value.decimalValue();
        if (seconds.precision() - (long) seconds.scale() > 9) return null;
        seconds = seconds.stripTrailingZeros();
        if (seconds.scale() > 3) return null;
        long millis = seconds.movePointRight(3).longValueExact();
        return LlmUsageStore.chargeableUpload(LlmStreamOutcome.SUCCESS, millis) ? millis : null;
    }

    private static LlmUsageStore.Counts copyUsage(JsonNode usage, ObjectNode target) {
        var counts = tokenUsage(usage);
        if (counts != null) {
            var reported = target.putObject("usage")
                    .put("type", "tokens")
                    .put("input_tokens", counts.input())
                    .put("output_tokens", counts.output())
                    .put("total_tokens", counts.total());
            var details = usage.path("input_token_details");
            if (whole(details.path("audio_tokens"))
                    && whole(details.path("text_tokens"))
                    && details.path("audio_tokens").longValue() <= counts.input()
                    && details.path("text_tokens").longValue()
                            <= counts.input() - details.path("audio_tokens").longValue()) {
                reported.putObject("input_token_details")
                        .set("audio_tokens", details.get("audio_tokens"))
                        .set("text_tokens", details.get("text_tokens"));
            }
        } else if (OpenAiChatJson.textEquals(usage.path("type"), "duration") && duration(usage.path("seconds"))) {
            target.putObject("usage").put("type", "duration").set("seconds", usage.get("seconds"));
        }
        return counts;
    }

    private static LlmUsageStore.Counts tokenUsage(JsonNode usage) {
        if (!OpenAiChatJson.textEquals(usage.path("type"), "tokens")) return null;
        var input = usage.path("input_tokens");
        var output = usage.path("output_tokens");
        var total = usage.path("total_tokens");
        if (!whole(input)
                || !whole(output)
                || !whole(total)
                || input.longValue() > total.longValue()
                || output.longValue() != total.longValue() - input.longValue()) return null;
        return new LlmUsageStore.Counts(input.longValue(), output.longValue(), null, total.longValue(), null);
    }

    private static boolean whole(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0;
    }

    private static boolean duration(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) && value.doubleValue() >= 0;
    }

    static final class Stream extends OpenAiStreams.BoundedChunks {
        private static final byte[] MARKER = "[DONE]".getBytes(StandardCharsets.US_ASCII);
        private final boolean diarized;
        private final boolean meterDuration;
        private volatile Long audioDurationMillis;
        private final LlmUsageAttempt usage;
        private boolean done;
        private volatile LlmUsageStore.Counts counts;

        Stream(Request input, int maxBytes, LlmUsageAttempt usage) {
            this(input, maxBytes, usage, false);
        }

        Stream(Request input, int maxBytes, LlmUsageAttempt usage, boolean meterDuration) {
            super(maxBytes);
            this.meterDuration = meterDuration;
            diarized = input.format() == Format.DIARIZED_JSON;
            this.usage = usage;
        }

        Long audioDurationMillis() {
            return audioDurationMillis;
        }

        @Override
        public LlmUsageStore.Counts counts() {
            return counts;
        }

        @Override
        byte[] end(boolean incomplete) {
            if (!done || incomplete) throw Failure.provider();
            return END;
        }

        @Override
        public byte[] project(byte[] data) {
            // A final transcript is mandatory. Some providers append a separate [DONE] marker.
            if (done) {
                if (Arrays.equals(data, MARKER)) return OpenAiStreamChunks.DONE;
                throw Failure.provider();
            }
            var source = meterDuration ? OpenAiChatJson.requestObject(data) : OpenAiChatJson.eventObject(data);
            if (source == null || source.has("error")) throw Failure.provider();
            var target = projectEvent(source);
            copyLogprobs(source.get("logprobs"), target);
            if (done) {
                counts = copyUsage(source.path("usage"), target);
                if (meterDuration) audioDurationMillis = reportedMillis(source, false);
            }
            if (usage != null) usage.content();
            return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(target));
        }

        private ObjectNode projectEvent(ObjectNode source) {
            var type = source.path("type");
            var target = OpenAiChatJson.JSON.createObjectNode().set("type", type);
            switch (type.stringValue("")) {
                case "transcript.text.delta" -> copyDelta(source, target);
                case "transcript.text.segment" -> copySegment(source, target);
                case "transcript.text.done" -> {
                    target.set("text", text(source.path("text")));
                    done = true;
                }
                default -> throw Failure.provider();
            }
            return target;
        }

        private static void copyDelta(ObjectNode source, ObjectNode target) {
            target.set("delta", text(source.path("delta")));
            var id = source.get("segment_id");
            if (id != null) target.set("segment_id", nonblank(id));
        }

        private void copySegment(ObjectNode source, ObjectNode target) {
            if (!diarized) throw Failure.provider();
            var start = source.path("start");
            var end = source.path("end");
            if (!duration(start) || !duration(end) || end.doubleValue() < start.doubleValue()) throw Failure.provider();
            target.set("id", nonblank(source.path("id")))
                    .set("speaker", nonblank(source.path("speaker")))
                    .set("start", start)
                    .set("end", end)
                    .set("text", text(source.path("text")));
        }

        private static JsonNode text(JsonNode value) {
            if (!value.isTextual()) throw Failure.provider();
            return value;
        }

        private static JsonNode nonblank(JsonNode value) {
            if (!OpenAiChatJson.nonempty(value)) throw Failure.provider();
            return value;
        }

        private static void copyLogprobs(JsonNode value, ObjectNode target) {
            if (value == null) return;
            if (!value.isArray()) throw Failure.provider();
            var logprobs = target.putArray("logprobs");
            for (var entry : value) logprobs.add(OpenAiChatLogprobs.entry(entry));
        }
    }

    private static void validateUtf8(byte[] bytes) {
        try (var reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder())) {
            char[] buffer = new char[2048];
            while (reader.read(buffer) != -1) {
                // Validate the full body without allocating a second complete transcript.
            }
        } catch (IOException invalid) {
            throw Failure.provider();
        }
    }
}
