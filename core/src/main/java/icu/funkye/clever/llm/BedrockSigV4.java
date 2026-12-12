package icu.funkye.clever.llm;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** SigV4 for Bedrock JSON requests, with signing primitives shared by S3 usage exports. */
final class BedrockSigV4 {
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();
    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();

    private BedrockSigV4() {}

    static Map<String, String> headers(
            URI uri,
            byte[] body,
            String region,
            String accessKey,
            String secret,
            String token,
            String accept,
            Instant now) {
        return headers(uri, body, region, accessKey, secret, token, accept, now, false);
    }

    static Map<String, String> mantleHeaders(
            URI uri, byte[] body, String region, String accessKey, String secret, String token, Instant now) {
        return headers(uri, body, region, accessKey, secret, token, "application/json", now, true);
    }

    private static Map<String, String> headers(
            URI uri,
            byte[] body,
            String region,
            String accessKey,
            String secret,
            String token,
            String accept,
            Instant now,
            boolean mantle) {
        String service = mantle ? "bedrock-mantle" : "bedrock";
        var fields = new TreeMap<String, String>();
        fields.put("accept", accept);
        fields.put("content-type", "application/json");
        if (mantle) fields.put("anthropic-version", AnthropicMessages.VERSION);
        return sign(
                "POST",
                service,
                uri,
                encode(uri.getRawPath(), true),
                fields,
                body,
                region,
                accessKey,
                secret,
                token,
                now);
    }

    static Map<String, String> sign(
            String method,
            String service,
            URI uri,
            String path,
            TreeMap<String, String> fields,
            byte[] body,
            String region,
            String accessKey,
            String secret,
            String token,
            Instant now) {
        String timestamp = TIME.format(now);
        String date = timestamp.substring(0, 8);
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        fields.put("host", authority(uri));
        fields.put("x-amz-date", timestamp);
        String digest = sha256(body);
        fields.put("x-amz-content-sha256", digest);
        if (token != null) fields.put("x-amz-security-token", token);
        String signed = String.join(";", fields.keySet());
        var canonicalHeaders = new StringBuilder();
        fields.forEach((name, value) ->
                canonicalHeaders.append(name).append(':').append(value).append('\n'));
        String canonical = method + "\n" + path + "\n\n" + canonicalHeaders + "\n" + signed + "\n" + digest;
        String input = ALGORITHM + "\n" + timestamp + "\n" + scope + "\n" + sha256(bytes(canonical));
        var key = hmac(hmac(hmac(hmac(bytes("AWS4" + secret), date), region), service), "aws4_request");
        fields.put(
                "authorization",
                ALGORITHM + " Credential=" + accessKey + "/" + scope + ", SignedHeaders=" + signed + ", Signature="
                        + HEX.formatHex(hmac(key, input)));
        return Map.copyOf(fields);
    }

    private static String authority(URI uri) {
        int port = uri.getPort();
        boolean standard = port < 0 || ("https".equals(uri.getScheme()) ? port == 443 : port == 80);
        return standard ? uri.getHost() : uri.getHost() + ":" + port;
    }

    static String encode(String value, boolean preserveSlash) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (byte raw : bytes(value)) {
            int c = Byte.toUnsignedInt(raw);
            if (c >= 'a' && c <= 'z'
                    || c >= 'A' && c <= 'Z'
                    || c >= '0' && c <= '9'
                    || c == '-'
                    || c == '_'
                    || c == '.'
                    || c == '~'
                    || preserveSlash && c == '/') {
                escaped.append((char) c);
            } else {
                escaped.append('%').append(UPPER_HEX.toHexDigits(raw));
            }
        }
        return escaped.toString();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] hmac(byte[] key, String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(bytes(value));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Bedrock request signing failed");
        }
    }

    private static String sha256(byte[] value) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Bedrock request signing failed");
        }
    }
}
