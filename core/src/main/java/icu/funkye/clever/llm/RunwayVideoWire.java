package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashMap;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Runway's 2024-11-06 text-to-video and task status wire contract. */
final class RunwayVideoWire {
    static final String ADAPTER = "runwayml";
    static final String ASSET_HOST = "dnznrvs05pmza.cloudfront.net";
    private static final String VERSION = "2024-11-06";
    private static final String GEN = "gen4.5";
    private static final Set<String> VEO_MODELS = Set.of("veo3.1", "veo3.1_fast");
    private static final Set<String> GEN_SIZES = Set.of("1280x720", "720x1280");
    private static final Set<String> VEO_SIZES = Set.of("1280x720", "720x1280", "1080x1920", "1920x1080");

    private RunwayVideoWire() {}

    static boolean supportsModel(String model) {
        return model != null && (GEN.equals(model) || VEO_MODELS.contains(model));
    }

    static OpenAiVideoWire.Submit normalize(OpenAiVideoWire.Submit submitted, String model) {
        if (!supportsModel(model)) throw Failure.provider();
        if (submitted.prompt().length() > 1000)
            throw Failure.invalid("prompt", "Expected a Runway video prompt of 1 to 1000 UTF-16 units.");
        boolean gen = GEN.equals(model);
        int seconds = submitted.seconds() == null ? (gen ? 5 : 8) : submitted.seconds();
        if (gen ? seconds < 2 || seconds > 10 : seconds != 4 && seconds != 6 && seconds != 8)
            throw Failure.invalid(
                    "seconds", gen ? "Expected a duration from 2 through 10 seconds." : "Expected 4, 6 or 8 seconds.");
        String size = submitted.size() == null ? "1280x720" : submitted.size();
        if (!(gen ? GEN_SIZES : VEO_SIZES).contains(size))
            throw Failure.invalid("size", "Unsupported size for the Runway video model.");
        return new OpenAiVideoWire.Submit(submitted.alias(), submitted.prompt(), seconds, size);
    }

    static ApacheLlmTransport.Request submit(URI base, String secret, String model, OpenAiVideoWire.Submit submitted) {
        var body = JSON.createObjectNode()
                .put("model", model)
                .put("promptText", submitted.prompt())
                .put("duration", submitted.seconds().intValue())
                .put("ratio", submitted.size().replace('x', ':'));
        return outgoing(
                base, "text_to_video", secret, "POST", JSON.writeValueAsBytes(body), ContentType.APPLICATION_JSON);
    }

    static ApacheLlmTransport.Request poll(URI base, String secret, String nativeId) {
        return outgoing(base, "tasks/" + OpenAiFilesWire.upstreamId(nativeId), secret, "GET", new byte[0], null);
    }

    private static ApacheLlmTransport.Request outgoing(
            URI base, String path, String secret, String method, byte[] payload, ContentType contentType) {
        String basePath = base.getRawPath();
        if (!basePath.endsWith("/v1") && !basePath.endsWith("/v1/")) path = "v1/" + path;
        var standard = OpenAiFiles.outgoing(base, path, secret, method, payload, contentType, "application/json");
        var headers = new HashMap<>(standard.headers());
        headers.put("X-Runway-Version", VERSION);
        return new ApacheLlmTransport.Request(standard.target(), headers, payload, contentType, method);
    }

    static ObjectNode project(ObjectNode remote, ObjectNode previous, String nativeId, boolean create) {
        if (!nativeId.equals(remote.path("id").stringValue(null))) throw Failure.provider();
        if (create) return OpenAiVideoWire.status(remote, previous, "queued");
        String status =
                switch (remote.path("status").stringValue(null)) {
                    case "PENDING", "THROTTLED" -> "queued";
                    case "RUNNING" -> "in_progress";
                    case "SUCCEEDED" -> "completed";
                    case "FAILED", "CANCELLED" -> "failed";
                    case null, default -> throw Failure.provider();
                };
        if ("completed".equals(status)) assetUrl(remote);
        return OpenAiVideoWire.status(remote, previous, status);
    }

    static URI asset(ObjectNode remote, Set<OpenAiVideoWire.Origin> origins) {
        return OpenAiVideoWire.assetUri(assetUrl(remote), origins);
    }

    private static String assetUrl(ObjectNode remote) {
        var output = remote.path("output");
        if (!output.isArray() || output.isEmpty()) throw Failure.provider();
        String url = output.path(0).stringValue(null);
        if (url == null || url.isBlank() || url.length() > 4096) throw Failure.provider();
        return url;
    }
}
