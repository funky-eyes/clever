package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

final class WanVideoWire {
    static final String ADAPTER = "alibaba";
    private static final Set<String> MODELS = Set.of(
            "wan2.1-t2v-plus",
            "wan2.1-t2v-turbo",
            "wan2.2-t2v-plus",
            "wan2.5-t2v-preview",
            "wan2.6-t2v",
            "wan2.7-t2v",
            "wan2.7-t2v-2026-06-12");
    private static final Set<String> SIZES_480 = Set.of("832x480", "480x832", "624x624");
    private static final Set<String> SIZES_720 = Set.of("1280x720", "720x1280", "960x960", "1088x832", "832x1088");
    private static final Set<String> SIZES_1080 =
            Set.of("1920x1080", "1080x1920", "1440x1440", "1632x1248", "1248x1632");
    private static final Map<String, Size> SIZES_27 = Map.of(
            "1280x720",
            new Size("720P", "16:9"),
            "720x1280",
            new Size("720P", "9:16"),
            "960x960",
            new Size("720P", "1:1"),
            "1104x832",
            new Size("720P", "4:3"),
            "832x1104",
            new Size("720P", "3:4"),
            "1920x1080",
            new Size("1080P", "16:9"),
            "1080x1920",
            new Size("1080P", "9:16"),
            "1440x1440",
            new Size("1080P", "1:1"),
            "1648x1248",
            new Size("1080P", "4:3"),
            "1248x1648",
            new Size("1080P", "3:4"));

    private WanVideoWire() {}

    static boolean supportsModel(String model) {
        return model != null && MODELS.contains(model);
    }

    static Set<OpenAiVideoWire.Origin> origins(String configured) {
        return OpenAiVideoWire.assetOriginsWithDefaults(
                configured,
                "dashscope-result-sh.oss-accelerate.aliyuncs.com",
                "dashscope-result-bj.oss-accelerate.aliyuncs.com");
    }

    static OpenAiVideoWire.Submit normalize(OpenAiVideoWire.Submit submitted, String model) {
        if (!supportsModel(model)) throw Failure.provider();
        boolean older = model.startsWith("wan2.1-") || model.startsWith("wan2.2-");
        if (older && submitted.prompt().codePointCount(0, submitted.prompt().length()) > 800)
            throw Failure.invalid("prompt", "Expected a Wan video prompt of 1 to 800 characters.");
        int seconds = submitted.seconds() == null ? 5 : submitted.seconds();
        if (older
                ? seconds != 5
                : model.equals("wan2.5-t2v-preview") ? seconds != 5 && seconds != 10 : seconds < 2 || seconds > 15)
            throw Failure.invalid("seconds", "Unsupported duration for the Wan video model.");
        String size =
                submitted.size() == null ? (model.startsWith("wan2.1-") ? "1280x720" : "1920x1080") : submitted.size();
        if (!supportsSize(size, model)) throw Failure.invalid("size", "Unsupported size for the Wan video model.");
        return new OpenAiVideoWire.Submit(submitted.alias(), submitted.prompt(), seconds, size);
    }

    private static boolean supportsSize(String size, String model) {
        if (model.startsWith("wan2.7-")) return SIZES_27.containsKey(size);
        return switch (model) {
            case "wan2.1-t2v-plus" -> SIZES_720.contains(size);
            case "wan2.1-t2v-turbo" -> SIZES_480.contains(size) || SIZES_720.contains(size);
            case "wan2.2-t2v-plus" -> SIZES_480.contains(size) || SIZES_1080.contains(size);
            case "wan2.5-t2v-preview" ->
                SIZES_480.contains(size) || SIZES_720.contains(size) || SIZES_1080.contains(size);
            default -> SIZES_720.contains(size) || SIZES_1080.contains(size);
        };
    }

    static ApacheLlmTransport.Request submit(URI base, String secret, String model, OpenAiVideoWire.Submit submitted) {
        var body = JSON.createObjectNode().put("model", model);
        body.putObject("input").put("prompt", submitted.prompt());
        var parameters = body.putObject("parameters");
        if (!model.startsWith("wan2.1-") && !model.startsWith("wan2.2-"))
            parameters.put("duration", submitted.seconds().intValue());
        if (model.startsWith("wan2.7-")) {
            var size = SIZES_27.get(submitted.size());
            parameters.put("resolution", size.resolution()).put("ratio", size.ratio());
        } else {
            parameters.put("size", submitted.size().replace('x', '*'));
        }
        byte[] bytes = JSON.writeValueAsBytes(body);
        var outgoing = OpenAiFiles.outgoing(
                nativeBase(base),
                "services/aigc/video-generation/video-synthesis",
                secret,
                "POST",
                bytes,
                ContentType.APPLICATION_JSON,
                "application/json");
        var headers = new HashMap<>(outgoing.headers());
        headers.put("X-DashScope-Async", "enable");
        return new ApacheLlmTransport.Request(outgoing.target(), headers, bytes, ContentType.APPLICATION_JSON, "POST");
    }

    static ApacheLlmTransport.Request poll(URI base, String secret, String id) {
        return OpenAiFiles.outgoing(
                nativeBase(base),
                "tasks/" + OpenAiFilesWire.upstreamId(id),
                secret,
                "GET",
                new byte[0],
                null,
                "application/json");
    }

    private static URI nativeBase(URI base) {
        String raw = base.toASCIIString();
        if (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        if (raw.endsWith("/api/v1")) return URI.create(raw);
        for (String suffix : List.of("/compatible-mode/v1", "/v1")) {
            if (raw.endsWith(suffix)) return URI.create(raw.substring(0, raw.length() - suffix.length()) + "/api/v1");
        }
        return OpenAiChatAdapter.endpoint(base, "api/v1");
    }

    static String taskId(ObjectNode response) {
        return OpenAiFilesWire.upstreamId(
                response.path("output").path("task_id").stringValue(null));
    }

    static ObjectNode project(ObjectNode remote, ObjectNode prior, String id) {
        if (!id.equals(taskId(remote))) throw Failure.provider();
        String status =
                switch (remote.path("output").path("task_status").stringValue(null)) {
                    case "PENDING" -> "queued";
                    case "RUNNING" -> "in_progress";
                    case "SUCCEEDED" -> "completed";
                    case "FAILED", "CANCELED", "UNKNOWN" -> "failed";
                    case null, default -> throw Failure.provider();
                };
        if ("completed".equals(status)) OpenAiVideoWire.requireAssetUrl(assetUrl(remote));
        return OpenAiVideoWire.status(remote, prior, status);
    }

    static String assetUrl(ObjectNode remote) {
        return remote.path("output").path("video_url").stringValue(null);
    }

    private record Size(String resolution, String ratio) {}
}
