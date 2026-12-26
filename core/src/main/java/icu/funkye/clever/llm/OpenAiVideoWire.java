package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.JsonContentType;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Shared video request and asset rules, plus the CogVideoX-3 provider wire. */
final class OpenAiVideoWire {
    static final String ADAPTER = "zhipuai";
    static final String KIND = "video";
    private static final Set<String> FIELDS = Set.of("model", "prompt", "seconds", "size");
    private static final Set<String> SIZES =
            Set.of("1280x720", "720x1280", "1024x1024", "1920x1080", "1080x1920", "2048x1080", "3840x2160");
    private static final Pattern PUBLIC_ID = Pattern.compile("video_[0-9a-f]{32}");
    private static final Pattern ASSET_PATH = Pattern.compile("/[A-Za-z0-9._/-]+[.]mp4");

    private OpenAiVideoWire() {}

    record Submit(String alias, String prompt, Integer seconds, String size) {
        ObjectNode upstream(String providerModel, String requestId) {
            return JSON.createObjectNode()
                    .put("model", providerModel)
                    .put("prompt", prompt)
                    .put("duration", seconds.intValue())
                    .put("size", size)
                    .put("request_id", requestId);
        }
    }

    static Submit submit(GatewayRequest request, int maxBytes) {
        if (request.body().length > maxBytes) throw Failure.tooLarge();
        var types = request.headerValues("content-type");
        if (types.size() == 1 && JsonContentType.matches(types.getFirst())) {
            var body = OpenAiChatJson.requestObject(request.body());
            if (body == null || !FIELDS.containsAll(body.propertyNames()))
                throw Failure.invalid(null, "Expected a video request with supported fields.");
            if (body.has("seconds")
                    && !body.path("seconds").isTextual()
                    && !(body.path("seconds").isIntegralNumber()
                            && body.path("seconds").canConvertToInt()))
                throw Failure.invalid("seconds", "Expected a whole number of seconds.");
            return fields(
                    text(body, "model"),
                    text(body, "prompt"),
                    !body.has("seconds")
                            ? null
                            : body.path("seconds").isTextual()
                                    ? body.path("seconds").stringValue(null)
                                    : Integer.toString(body.path("seconds").intValue()),
                    text(body, "size"));
        }
        var form = LlmMultipartForm.parse(request.body(), types, maxBytes);
        var body = JSON.createObjectNode();
        for (var part : form.parts()) {
            if (!FIELDS.contains(part.name()) || body.has(part.name()) || part.filename() != null)
                throw Failure.invalid(null, "Expected distinct text-only video parameters.");
            body.put(part.name(), form.text(part, 2048));
        }
        return fields(text(body, "model"), text(body, "prompt"), text(body, "seconds"), text(body, "size"));
    }

    private static String text(ObjectNode body, String name) {
        if (!body.has(name)) return null;
        var value = body.path(name).stringValue(null);
        if (value == null) throw Failure.invalid(name, "Expected a text video parameter.");
        return value;
    }

    private static Submit fields(String alias, String prompt, String seconds, String size) {
        if (alias == null || alias.isBlank() || alias.length() > 128)
            throw Failure.invalid("model", "Expected one Video model alias.");
        if (prompt == null
                || prompt.isBlank()
                || prompt.codePointCount(0, prompt.length()) > 1000
                || prompt.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))
            throw Failure.invalid("prompt", "Expected a nonblank video prompt of at most 1000 characters.");
        if (seconds != null && !seconds.matches("[1-9][0-9]?"))
            throw Failure.invalid("seconds", "Expected a whole number of seconds.");
        return new Submit(alias, prompt, seconds == null ? null : Integer.valueOf(seconds), size);
    }

    static Submit zhipu(Submit submitted) {
        if (submitted.prompt().codePointCount(0, submitted.prompt().length()) > 512)
            throw Failure.invalid("prompt", "Expected a video prompt of 1 to 512 characters.");
        int seconds = submitted.seconds() == null ? 5 : submitted.seconds();
        if (seconds != 5 && seconds != 10) throw Failure.invalid("seconds", "Expected a duration of 5 or 10 seconds.");
        String size = submitted.size() == null ? "1280x720" : submitted.size();
        if (!SIZES.contains(size)) throw Failure.invalid("size", "Unsupported video size.");
        return new Submit(submitted.alias(), submitted.prompt(), seconds, size);
    }

    static boolean publicId(String id) {
        return id != null && PUBLIC_ID.matcher(id).matches();
    }

    static String requestId(String publicId) {
        if (!publicId(publicId)) throw new IllegalArgumentException("Invalid public video ID");
        return publicId.substring("video_".length());
    }

    static ObjectNode initial(Submit submit, String id, long now, long expiresAt) {
        return JSON.createObjectNode()
                .put("id", id)
                .put("object", "video")
                .put("model", submit.alias())
                .put("created_at", now)
                .put("expires_at", expiresAt)
                .put("seconds", Integer.toString(submit.seconds()))
                .put("size", submit.size());
    }

    static ObjectNode project(ObjectNode remote, ObjectNode prior, String providerModel, String nativeId) {
        if (!providerModel.equals(remote.path("model").stringValue(null))
                || !requestId(prior.path("id").stringValue(null))
                        .equals(remote.path("request_id").stringValue(null))
                || (remote.hasNonNull("id")
                        && !nativeId.equals(remote.path("id").stringValue(null)))) throw Failure.provider();
        String status =
                switch (remote.path("task_status").stringValue(null)) {
                    case "PROCESSING" -> "in_progress";
                    case "SUCCESS" -> "completed";
                    case "FAIL" -> "failed";
                    case null, default -> throw Failure.provider();
                };
        return status(remote, prior, status);
    }

    static ObjectNode status(ObjectNode remote, ObjectNode prior, String status) {
        // A failed job may carry private provider diagnostics. Any other status must be unambiguous.
        if (remote.hasNonNull("error") && !"failed".equals(status)) throw Failure.provider();
        var result = prior.deepCopy().put("status", status).put("progress", "completed".equals(status) ? 100 : 0);
        if ("failed".equals(status))
            result.putObject("error")
                    .put("code", "video_generation_failed")
                    .put("message", "The video provider could not complete generation.");
        return result;
    }

    static boolean terminal(String status) {
        return "completed".equals(status) || "failed".equals(status);
    }

    static void validateQuery(GatewayRequest request, boolean content) {
        if (request.query() == null || request.query().isEmpty()) return;
        try {
            if (content && request.queryParams().equals(java.util.Map.of("variant", List.of("video")))) return;
        } catch (IllegalArgumentException ignored) {
            throw Failure.invalid("variant", "Invalid video query.");
        }
        throw Failure.invalid("variant", "Only the original video rendition is available.");
    }

    static Set<Origin> assetOrigins(String configured) {
        return assetOriginsWithDefaults(configured, "sfile.chatglm.cn");
    }

    static Set<Origin> assetOriginsWithDefaults(String configured, String... defaultHosts) {
        return exactOrigins(configured, "CLEVER_LLM_VIDEO_ASSET_ORIGINS", defaultHosts);
    }

    static Set<Origin> redirectOrigins(String configured) {
        return exactOrigins(configured, "CLEVER_LLM_VIDEO_REDIRECT_ORIGINS");
    }

    private static Set<Origin> exactOrigins(String configured, String setting, String... defaultHosts) {
        var origins = new HashSet<Origin>();
        for (String host : defaultHosts) origins.add(new Origin(host, 443));
        if (configured == null || configured.isBlank()) return Set.copyOf(origins);
        for (var item : configured.split(",", -1)) {
            URI uri;
            try {
                uri = URI.create(item.trim());
            } catch (IllegalArgumentException ignored) {
                throw new IllegalArgumentException(setting + " requires exact HTTPS origins");
            }
            Origin origin = origin(uri);
            if (origin == null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    || uri.getRawQuery() != null)
                throw new IllegalArgumentException(setting + " requires exact HTTPS origins");
            origins.add(origin);
        }
        return Set.copyOf(origins);
    }

    record Origin(String host, int port) {}

    // The caller may receive a bearer URL only for an explicitly authorized asset origin.
    // Apply this after assetUri, the outbound target policy and the fresh job grant.
    static String redirectLocation(URI asset, Set<Origin> allowed, String providerKey) {
        if (!allowed.contains(origin(asset))) return null;
        String location = asset.toASCIIString();
        String query = asset.getQuery();
        if (location.length() > 4096
                || location.contains(providerKey)
                || query != null
                        && (query.contains(providerKey) || query.codePoints().anyMatch(Character::isISOControl)))
            throw Failure.provider();
        return location;
    }

    private static Origin origin(URI uri) {
        int port = uri.getPort();
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || port == 0
                || port > 65535) return null;
        return new Origin(uri.getHost().toLowerCase(Locale.ROOT), port < 0 ? 443 : port);
    }

    static URI asset(ObjectNode remote, Set<Origin> origins) {
        var results = remote.path("video_result");
        String url = results.isArray() && results.size() == 1
                ? results.path(0).path("url").stringValue(null)
                : null;
        return assetUri(url, origins);
    }

    static URI assetUri(String url, Set<Origin> origins) {
        requireAssetUrl(url);
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ignored) {
            throw Failure.provider();
        }
        Origin origin = origin(uri);
        String path = uri.getRawPath();
        if (origin == null
                || !origins.contains(origin)
                || !ASSET_PATH.matcher(path).matches()
                || path.startsWith("/../")
                || !uri.normalize().equals(uri)) throw Failure.provider();
        return uri;
    }

    static void requireAssetUrl(String url) {
        if (url == null || url.isBlank() || url.length() > 4096) throw Failure.provider();
    }

    static int contentLength(HttpHeaders headers, int limit) {
        var types = headers.allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst(), "video/mp4")) throw Failure.provider();
        var encodings = headers.allValues("content-encoding");
        if (!encodings.isEmpty() && (encodings.size() != 1 || !"identity".equalsIgnoreCase(encodings.getFirst())))
            throw Failure.provider();
        var lengths = headers.allValues("content-length");
        if (lengths.isEmpty()) return -1;
        String value = lengths.getFirst();
        if (lengths.size() != 1
                || value.isEmpty()
                || value.length() > 10
                || !value.chars().allMatch(c -> c >= '0' && c <= '9')) throw Failure.provider();
        long length = Long.parseLong(value);
        if (length <= 0 || length > limit) throw Failure.provider();
        return (int) length;
    }

    static Failure assetNotFound() {
        return new Failure(
                404, "invalid_request_error", "video_asset_not_found", null, "The video asset is unavailable.");
    }
}
