package icu.funkye.clever.auth;

import icu.funkye.clever.llm.LlmResourceTags;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Static issuer allowlist for non-sensitive cost classifications. Never copy the claims object. */
final class LlmOidcTagClaims {
    private static final Pattern PATH =
            Pattern.compile("(?:https://[A-Za-z0-9.-]++/)?[A-Za-z0-9_-]++(?:[./][A-Za-z0-9_-]++)*+");
    private static final Set<String> RESERVED = Set.of(
            "iss",
            "issuer",
            "sub",
            "subject",
            "aud",
            "audience",
            "azp",
            "exp",
            "iat",
            "nbf",
            "jti",
            "sid",
            "nonce",
            "authtime",
            "acr",
            "amr",
            "cnf",
            "athash",
            "chash",
            "scope",
            "scp",
            "role",
            "roles",
            "roleid",
            "permission",
            "permissions",
            "entitlements",
            "realmaccess",
            "resourceaccess",
            "id",
            "userid",
            "callerid",
            "teamid",
            "memberid",
            "clientid",
            "accountid",
            "sessionid",
            "tenantid",
            "emailverified",
            "name",
            "givenname",
            "middlename",
            "familyname",
            "preferredusername",
            "nickname",
            "username",
            "profile",
            "picture",
            "website",
            "gender",
            "birthdate",
            "zoneinfo",
            "locale",
            "address",
            "updatedat",
            "cookie",
            "bearer",
            "assertion",
            "signature",
            "authorization",
            "jwt",
            "jwks",
            "jwk");
    private static final Pattern SENSITIVE =
            Pattern.compile("token|password|passwd|secret|credential|apikey|privatekey|accesskey|email|phone");
    private static final Pattern TOKEN = Pattern.compile("(?i)^(?:bearer |basic |-----begin |eyJ[A-Za-z0-9_-]*+\\.)");

    private record Claim(String name, List<String> path) {
        JsonNode value(JsonNode claims) {
            var direct = claims.get(name);
            if (direct != null) return direct;
            for (String segment : path) claims = claims.path(segment);
            return claims;
        }
    }

    private final Map<String, Claim> claims;

    private LlmOidcTagClaims(Map<String, Claim> claims) {
        this.claims = Map.copyOf(claims);
    }

    static LlmOidcTagClaims parse(JsonNode entries) {
        if (entries == null) return new LlmOidcTagClaims(Map.of());
        if (!entries.isObject() || entries.size() > 32) throw invalid();
        var claims = new HashMap<String, Claim>();
        for (var entry : entries.properties()) {
            String tag = entry.getKey();
            String path = entry.getValue().stringValue(null);
            if (!LlmResourceTags.validKey(tag)
                    || reserved(tag)
                    || path == null
                    || path.length() > 512
                    || !PATH.matcher(path).matches()) throw invalid();
            String name = path.startsWith("https://") ? path.substring(path.indexOf('/', 8) + 1) : path;
            for (String segment : name.split("[./]")) if (reserved(segment)) throw invalid();
            claims.put(tag, new Claim(path, List.of(path.split("\\."))));
        }
        return new LlmOidcTagClaims(claims);
    }

    private static boolean reserved(String value) {
        String name = value.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
        return RESERVED.contains(name) || SENSITIVE.matcher(name).find();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("CLEVER_LLM_OIDC_ISSUERS requires valid non-sensitive tag_claims");
    }

    Map<String, String> select(JsonNode verified) {
        if (claims.isEmpty()) return Map.of();
        var selected = new HashMap<String, String>();
        claims.forEach((tag, claim) -> {
            String value = value(claim.value(verified));
            if (value != null) selected.put(tag, value);
        });
        return Map.copyOf(selected);
    }

    private static String value(JsonNode node) {
        if (!node.isArray()) return scalar(node);
        // The source contract sorts by UTF-8 bytes, including supplementary code points.
        var distinct = new TreeSet<String>((a, b) ->
                Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));
        for (var child : node) {
            String part = scalar(child);
            if (part == null) return null;
            distinct.add(part);
        }
        String joined = String.join(",", distinct);
        return LlmResourceTags.validValue(joined) ? joined : null;
    }

    private static String scalar(JsonNode node) {
        if (node.isFloatingPointNumber() && !Double.isFinite(node.doubleValue())) return null;
        String value = node.isNumber() ? node.toString() : node.stringValue(null);
        return LlmResourceTags.validValue(value) && !TOKEN.matcher(value).find() && !value.contains("@") ? value : null;
    }
}
