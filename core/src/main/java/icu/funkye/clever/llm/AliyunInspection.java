package icu.funkye.clever.llm;

import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static icu.funkye.clever.llm.LlmExternalChatInspector.Unavailable;
import static icu.funkye.clever.llm.LlmScreeningResult.verdict;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Signed Aliyun Green RPC requests. The signing secret is never added to the body. */
final class AliyunInspection {
    private AliyunInspection() {}

    static LlmScreeningResult inspect(
            LlmScreeningService.Aliyun policy,
            LlmChatGuardrails.Direction direction,
            LlmScreeningClient.Keys keys,
            List<String> texts,
            LlmScreeningClient.Exchange exchange)
            throws Exception {
        boolean output = direction == LlmChatGuardrails.Direction.OUTPUT;
        String session = output ? UUID.randomUUID().toString() : null;
        var chunks = LlmScreeningClient.chunks(texts, 2000, 128);
        for (String chunk : chunks) {
            var params = JSON.createObjectNode().put("content", chunk);
            if (output) {
                params.put("sessionId", session);
                if (policy.ai()) params.put("chatId", session);
            }
            String service = output ? "response" : "query";
            service = policy.ai()
                    ? service + ("pro".equals(policy.level()) ? "_security_check_pro" : "_security_check")
                    : "llm_" + service + "_moderation";
            var reply = exchange.send(
                    policy.endpoint(),
                    Map.of("Accept", "application/json"),
                    form(policy, keys, service, params.toString()),
                    ContentType.APPLICATION_FORM_URLENCODED);
            var code = reply.path("Code");
            var data = reply.path("Data");
            if (!code.isIntegralNumber() || !code.canConvertToInt() || code.intValue() != 200 || !data.isObject())
                throw new Unavailable();
            if (!policy.ai()) {
                if (rank(data.path("RiskLevel").stringValue("")) >= rank(policy.level())) return verdict(texts, true);
                if (reply.has("error")) throw new Unavailable();
                continue;
            }
            switch (data.path("Suggestion").stringValue("")) {
                case "pass", "watch" -> {
                    if (reply.has("error")) throw new Unavailable();
                }
                case "block" -> {
                    return verdict(texts, true);
                }
                case "mask" -> {
                    if (reply.has("error") || chunks.size() != 1 || texts.size() != 1) return verdict(texts, true);
                    return mask(texts, data.path("Detail"));
                }
                default -> throw new Unavailable();
            }
        }
        return verdict(texts, false);
    }

    private static LlmScreeningResult mask(List<String> texts, JsonNode details) {
        JsonNode masked = null;
        if (!details.isArray()) return verdict(texts, true);
        for (var detail : details) {
            if (!"sensitiveData".equals(detail.path("Type").textValue())
                    || !"mask".equals(detail.path("Suggestion").textValue())) return verdict(texts, true);
            var results = detail.path("Result");
            if (!results.isArray() || results.isEmpty()) return verdict(texts, true);
            for (var result : results) {
                var value = result.at("/Ext/Desensitization");
                if (!value.isTextual() || masked != null && !value.equals(masked)) return verdict(texts, true);
                masked = value;
            }
        }
        return LlmScreeningResult.rewrite(texts, JSON.createArrayNode().add(masked), null);
    }

    private static int rank(String level) {
        return switch (level) {
            case "none" -> 0;
            case "low" -> 1;
            case "medium" -> 2;
            case "high" -> 3;
            default -> throw new Unavailable();
        };
    }

    private static byte[] form(
            LlmScreeningService.Aliyun policy, LlmScreeningClient.Keys keys, String service, String parameters)
            throws GeneralSecurityException {
        var fields = new TreeMap<String, String>();
        fields.put("AccessKeyId", keys.id());
        fields.put("Action", policy.ai() ? "MultiModalGuard" : "TextModerationPlus");
        fields.put("Format", "JSON");
        fields.put("RegionId", policy.region());
        fields.put("Service", service);
        fields.put("ServiceParameters", parameters);
        fields.put("SignatureMethod", "HMAC-SHA1");
        fields.put("SignatureNonce", UUID.randomUUID().toString());
        fields.put("SignatureVersion", "1.0");
        fields.put("Timestamp", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        fields.put("Version", "2022-03-02");
        var canonical = new java.util.StringJoiner("&");
        fields.forEach((key, value) -> canonical.add(key + "=" + BedrockSigV4.encode(value, false)));
        String body = canonical.toString();
        return (body + "&Signature=" + BedrockSigV4.encode(sign(body, keys.secret()), false))
                .getBytes(StandardCharsets.US_ASCII);
    }

    static String sign(String encodedForm, String secret) throws GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec((secret + "&").getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        var data = ("POST&%2F&" + BedrockSigV4.encode(encodedForm, false)).getBytes(StandardCharsets.US_ASCII);
        return Base64.getEncoder().encodeToString(mac.doFinal(data));
    }
}
