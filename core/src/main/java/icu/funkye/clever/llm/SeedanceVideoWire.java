package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.Map;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static java.util.Map.entry;

final class SeedanceVideoWire {
    static final String ADAPTER = "volcengine";
    private static final String TASKS = "contents/generations/tasks";
    private static final Pattern MODEL =
            Pattern.compile("doubao-seedance-2-(?:0(?:-fast|-mini)?|5(?:-flash)?)-[0-9]{6}");
    private static final Pattern ENDPOINT = Pattern.compile("ep-[A-Za-z0-9][A-Za-z0-9-]{0,126}");
    private static final Map<String, Size> SIZES = Map.ofEntries(
            entry("752x560", new Size("480p", "4:3")),
            entry("640x640", new Size("480p", "1:1")),
            entry("560x752", new Size("480p", "3:4")),
            entry("992x432", new Size("480p", "21:9")),
            entry("1280x720", new Size("720p", "16:9")),
            entry("1112x834", new Size("720p", "4:3")),
            entry("960x960", new Size("720p", "1:1")),
            entry("834x1112", new Size("720p", "3:4")),
            entry("720x1280", new Size("720p", "9:16")),
            entry("1470x630", new Size("720p", "21:9")),
            entry("1920x1080", new Size("1080p", "16:9")),
            entry("1664x1248", new Size("1080p", "4:3")),
            entry("1440x1440", new Size("1080p", "1:1")),
            entry("1248x1664", new Size("1080p", "3:4")),
            entry("1080x1920", new Size("1080p", "9:16")),
            entry("2206x946", new Size("1080p", "21:9")),
            entry("3840x2160", new Size("4k", "16:9")),
            entry("3326x2494", new Size("4k", "4:3")),
            entry("2880x2880", new Size("4k", "1:1")),
            entry("2494x3326", new Size("4k", "3:4")),
            entry("2160x3840", new Size("4k", "9:16")),
            entry("4398x1886", new Size("4k", "21:9")));

    private SeedanceVideoWire() {}

    static boolean supportsModel(String model) {
        return model != null
                && (MODEL.matcher(model).matches() || ENDPOINT.matcher(model).matches());
    }

    static OpenAiVideoWire.Submit normalize(OpenAiVideoWire.Submit submitted, String model) {
        if (!supportsModel(model)) throw Failure.provider();
        int max = model.startsWith("doubao-seedance-2-5-") ? 30 : 15;
        int seconds = submitted.seconds() == null ? 5 : submitted.seconds();
        if (seconds < 4 || seconds > max)
            throw Failure.invalid("seconds", "Expected a duration from 4 through " + max + " seconds.");
        String size = submitted.size() == null ? "1280x720" : submitted.size();
        var dimensions = size(model, size);
        boolean limited = model.startsWith("ep-")
                || model.contains("-fast-")
                || model.contains("-mini-")
                || model.contains("-flash-");
        if (dimensions == null
                || (limited && !"480p".equals(dimensions.resolution()) && !"720p".equals(dimensions.resolution())))
            throw Failure.invalid("size", "Unsupported size for the Seedance video model.");
        return new OpenAiVideoWire.Submit(submitted.alias(), submitted.prompt(), seconds, size);
    }

    private static Size size(String model, String size) {
        if (model.startsWith("doubao-seedance-2-5-")) {
            if ("854x480".equals(size)) return new Size("480p", "16:9");
            if ("480x854".equals(size)) return new Size("480p", "9:16");
        }
        if (model.startsWith("doubao-seedance-2-0-")) {
            if ("864x496".equals(size)) return new Size("480p", "16:9");
            if ("496x864".equals(size)) return new Size("480p", "9:16");
        }
        return SIZES.get(size);
    }

    static ApacheLlmTransport.Request submit(URI base, String secret, String model, OpenAiVideoWire.Submit submitted) {
        var size = size(model, submitted.size());
        var body = JSON.createObjectNode()
                .put("model", model)
                .put("duration", submitted.seconds().intValue())
                .put("resolution", size.resolution())
                .put("ratio", size.ratio());
        body.putArray("content").addObject().put("type", "text").put("text", submitted.prompt());
        return OpenAiFiles.outgoing(
                base,
                path(base, TASKS),
                secret,
                "POST",
                JSON.writeValueAsBytes(body),
                ContentType.APPLICATION_JSON,
                "application/json");
    }

    static ApacheLlmTransport.Request poll(URI base, String secret, String id) {
        return OpenAiFiles.outgoing(
                base,
                path(base, TASKS + "/" + OpenAiFilesWire.upstreamId(id)),
                secret,
                "GET",
                new byte[0],
                null,
                "application/json");
    }

    private static String path(URI base, String suffix) {
        String path = base.getRawPath();
        return path.endsWith("/api/v3") || path.endsWith("/api/v3/") ? suffix : "api/v3/" + suffix;
    }

    static ObjectNode project(ObjectNode remote, ObjectNode prior, String id, boolean create) {
        if (!id.equals(remote.path("id").stringValue(null))) throw Failure.provider();
        if (create) return OpenAiVideoWire.status(remote, prior, "queued");
        String status =
                switch (remote.path("status").stringValue(null)) {
                    case "queued" -> "queued";
                    case "running" -> "in_progress";
                    case "succeeded" -> "completed";
                    case "cancelled", "failed", "expired" -> "failed";
                    case null, default -> throw Failure.provider();
                };
        if ("completed".equals(status)) OpenAiVideoWire.requireAssetUrl(assetUrl(remote));
        return OpenAiVideoWire.status(remote, prior, status);
    }

    static String assetUrl(ObjectNode remote) {
        return remote.path("content").path("video_url").stringValue(null);
    }

    private record Size(String resolution, String ratio) {}
}
