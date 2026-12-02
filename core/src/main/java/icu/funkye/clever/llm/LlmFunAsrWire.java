package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

final class LlmFunAsrWire {
    static final String PATH = "/api-ws/v1/inference";
    static final String CHINA_ADAPTER = "alibaba-cn";
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    // DashScope SDKs can produce UUIDs either with or without separators.
    private static final Pattern ID =
            Pattern.compile("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final long MAX_DURATION_MILLIS = 86_400_000;

    private LlmFunAsrWire() {}

    static boolean supports(String adapter) {
        return WanVideoWire.ADAPTER.equals(adapter) || CHINA_ADAPTER.equals(adapter);
    }

    static boolean model(String value) {
        return value != null && MODEL.matcher(value).matches();
    }

    static LlmRealtimeWire.Target target(URI base, UpstreamTargetPolicy policy) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null) throw OpenAiApi.Failure.provider();
        String path = base.getRawPath();
        if (path == null || !path.matches("(?:/[A-Za-z0-9_-]+)*/?")) throw OpenAiApi.Failure.provider();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        for (String suffix : new String[] {"/compatible-mode/v1", "/api/v1", "/v1"}) {
            if (!path.endsWith(suffix)) continue;
            path = path.substring(0, path.length() - suffix.length());
            break;
        }
        if (!path.endsWith(PATH)) path += PATH;
        return LlmRealtimeWire.pin(base, path, policy);
    }

    record Start(String id, String alias, ObjectNode event) {
        String forward(String providerModel) {
            ((ObjectNode) event.get("payload")).put("model", providerModel);
            return JSON.writeValueAsString(event);
        }
    }

    static Start start(String text) {
        var event = command(text);
        if (event == null) return null;
        var header = event.path("header");
        var payload = event.path("payload");
        String id = header.path("task_id").stringValue(null);
        String alias = payload.path("model").stringValue(null);
        if (!textEquals(header.path("action"), "run-task")
                || id == null
                || !ID.matcher(id).matches()
                || !model(alias)
                || !textEquals(payload.path("task_group"), "audio")
                || !textEquals(payload.path("task"), "asr")
                || !textEquals(payload.path("function"), "recognition")) return null;
        return new Start(id, alias, event);
    }

    static boolean finish(String text, String id) {
        var event = command(text);
        return event != null
                && textEquals(event.at("/header/action"), "finish-task")
                && textEquals(event.at("/header/task_id"), id);
    }

    private static ObjectNode command(String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return bytes.length <= icu.funkye.clever.routing.WebSocketEndpoint.MAX_MESSAGE_BYTES
                ? OpenAiChatJson.object(bytes)
                : null;
    }

    record Event(String kind, Long durationMillis) {}

    static Event received(String text, String id) {
        var event = command(text);
        if (event == null || !textEquals(event.at("/header/task_id"), id)) return null;
        String kind = event.at("/header/event").stringValue(null);
        if (kind == null) return null;
        var duration = event.at("/payload/usage/duration");
        if (duration.isMissingNode() || duration.isNull()) return new Event(kind, null);
        if (!duration.isNumber()) return null;
        try {
            // Reject an unbounded exponent before converting the reported duration to milliseconds.
            double seconds = duration.doubleValue();
            if (!Double.isFinite(seconds) || seconds < 0 || seconds > MAX_DURATION_MILLIS / 1000) return null;
            long millis = BigDecimal.valueOf(seconds)
                    .movePointRight(3)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact();
            return new Event(kind, millis);
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    static String failure(String id, String code, String message) {
        var event = JSON.createObjectNode();
        event.putObject("header")
                .put("task_id", id)
                .put("event", "task-failed")
                .put("error_code", code)
                .put("error_message", message);
        event.putObject("payload");
        return JSON.writeValueAsString(event);
    }
}
