package icu.funkye.clever.auth;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageAttribution;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;

/** Derive usage-only pseudonyms from the verified inference identity before discarding its claims. */
final class LlmUsageIdentity {
    static final String SETTING = "CLEVER_LLM_USAGE_ATTRIBUTION_KEY";
    private static final String ALGORITHM = "HmacSHA256";
    private static final LlmUsageIdentity DISABLED = new LlmUsageIdentity(null);
    private final SecretKeySpec key;

    private LlmUsageIdentity(SecretKeySpec key) {
        this.key = key;
    }

    static LlmUsageIdentity parse(String value) {
        if (value == null) return DISABLED;
        if (value.length() > 44) throw invalidKey();
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException malformed) {
            throw invalidKey();
        }
        try {
            if (decoded.length != 32) throw invalidKey();
            return new LlmUsageIdentity(new SecretKeySpec(decoded, ALGORITHM));
        } finally {
            Arrays.fill(decoded, (byte) 0);
        }
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException(SETTING + " must be a Base64-encoded 32-byte key");
    }

    LlmUsageAttribution local(Set<String> teams, String member) {
        if (key == null || teams == null || teams.size() != 1) return null;
        if (teams.contains(LlmRegistry.PLATFORM) || "bootstrap".equals(member)) return null;
        try {
            return new LlmUsageAttribution(digest("member", teams.iterator().next(), member), null, null);
        } catch (CharacterCodingException malformed) {
            return null;
        }
    }

    LlmUsageAttribution oidc(String team, OidcAuthenticator.OidcIdentity verified, String mapping) {
        if (key == null) return null;
        var issuer = verified.issuer();
        try {
            return new LlmUsageAttribution(
                    digest("oidc-user", team, issuer, verified.subject()),
                    digest("issuer", team, issuer),
                    mapping == null ? null : digest("mapping", team, issuer, mapping));
        } catch (CharacterCodingException malformed) {
            // Avoid conflating ill-formed UTF-16 with a subject containing the replacement character.
            return null;
        }
    }

    private String digest(String... parts) throws CharacterCodingException {
        Mac mac;
        try {
            mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Usage attribution HMAC unavailable");
        }
        append(mac, "clever.llm.usage.v1");
        for (String part : parts) append(mac, part);
        return HexFormat.of().formatHex(mac.doFinal());
    }

    private static void append(Mac mac, String part) throws CharacterCodingException {
        var bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(part));
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.remaining()).array());
        mac.update(bytes);
    }
}
