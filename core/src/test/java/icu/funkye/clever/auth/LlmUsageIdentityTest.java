package icu.funkye.clever.auth;

import icu.funkye.clever.llm.LlmRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LlmUsageIdentityTest {
    static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String ISSUER = "https://issuer.test";

    @Test
    void derivesVersionedTeamScopedPseudonymsWithoutTokenOrProfileMetadata() {
        var keys = LlmUsageIdentity.parse(KEY);
        var user = identity(ISSUER, "Alice");
        var local = keys.local(Set.of("team-a"), "Alice");
        var direct = keys.oidc("team-a", user, null);
        var mapped = keys.oidc("team-a", user, "admins");
        // Independent HMAC-SHA256 vectors, with unsigned 32-bit big-endian UTF-8 byte lengths.
        assertThat(local.userKey()).isEqualTo("47f4faec505fe5eafa67dc8d3c927a059c57eff0f3a7787e744df2b6183e371b");
        assertThat(local.issuerKey()).isNull();
        assertThat(local.mappingKey()).isNull();
        assertThat(mapped.userKey()).isEqualTo("74c0e2dacface835a9e2f3490a7f374625db4c4438e4059f7ab0395614d2e0d6");
        assertThat(mapped.issuerKey()).isEqualTo("7caa40e1e6fe31c62a93751f3aa09fcc4df7223103fb2449335ae7e6fb873ef5");
        assertThat(mapped.mappingKey()).isEqualTo("98ce59a402840db26b1743578c1efd3da627c110a2de31dbeeb63e0abe0ea5bf");
        assertThat(direct.mappingKey()).isNull();
        assertThat(direct.userKey()).isEqualTo(mapped.userKey());
        assertThat(direct.issuerKey()).isEqualTo(mapped.issuerKey());
        var renamed = keys.oidc("team-a", user, "guests");
        assertThat(renamed.userKey()).isEqualTo(mapped.userKey());
        assertThat(renamed.mappingKey()).isNotEqualTo(mapped.mappingKey());
        var lower = keys.oidc("team-a", identity(ISSUER, "alice"), "admins");
        assertThat(lower.userKey()).isNotEqualTo(mapped.userKey());
        assertThat(lower.mappingKey()).isEqualTo(mapped.mappingKey());
        for (var other : List.of(
                keys.oidc("team-b", user, "admins"),
                keys.oidc("team-a", identity("https://other.test", "Alice"), "admins"),
                LlmUsageIdentity.parse(Base64.getEncoder().encodeToString(new byte[32]))
                        .oidc("team-a", user, "admins"))) {
            assertThat(other.userKey()).isNotEqualTo(mapped.userKey());
            assertThat(other.issuerKey()).isNotEqualTo(mapped.issuerKey());
            assertThat(other.mappingKey()).isNotEqualTo(mapped.mappingKey());
        }
        assertThat(keys.local(Set.of("team-b"), "Alice")).isNotEqualTo(local);
        assertThat(keys.local(Set.of("team-a"), "Bob")).isNotEqualTo(local);
        assertThat(keys.toString()).doesNotContain(KEY);
    }

    @Test
    void omitsUnscopedAndNonHumanCredentialsAndNeverNormalizesInvalidUnicode() {
        var keys = LlmUsageIdentity.parse(KEY);
        assertThat(keys.local(null, "user")).isNull();
        assertThat(keys.local(Set.of(), "user")).isNull();
        assertThat(keys.local(Set.of("team-a", "team-b"), "user")).isNull();
        assertThat(keys.local(Set.of(LlmRegistry.PLATFORM), "user")).isNull();
        assertThat(keys.local(Set.of("team-a"), "bootstrap")).isNull();
        var invalid = String.valueOf((char) 0xd800);
        assertThat(keys.oidc("team-a", identity(ISSUER, invalid), "admins")).isNull();
        assertThat(keys.oidc("team-a", identity(ISSUER, "Alice"), invalid)).isNull();
        assertThat(keys.local(Set.of("team-a"), invalid)).isNull();
        var disabled = LlmUsageIdentity.parse(null);
        assertThat(disabled.local(Set.of("team-a"), "user")).isNull();
        assertThat(disabled.oidc("team-a", identity(ISSUER, "Alice"), "admins")).isNull();
        for (var bad : List.of("", " ", "not:base64", Base64.getEncoder().encodeToString(new byte[31]), KEY + "!!!")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmOidcCallers.disabled().withUsageAttributionKey(bad))
                    .withMessage("CLEVER_LLM_USAGE_ATTRIBUTION_KEY must be a Base64-encoded 32-byte key")
                    .withNoCause();
        }
    }

    private static OidcAuthenticator.OidcIdentity identity(String issuer, String subject) {
        return new OidcAuthenticator.OidcIdentity(issuer, subject, null, null, false, null);
    }

    @Test
    void rejectsMalformedStartupKeyEvenWithoutOidc() throws Exception {
        var command = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        Startup.class.getName())
                .redirectErrorStream(true);
        command.environment().remove("CLEVER_CONFIG_FILE");
        command.environment().put("CLEVER_LLM_OIDC_ISSUERS", "");
        command.environment().put("CLEVER_LLM_USAGE_ATTRIBUTION_KEY", "invalid-test-secret!");
        var process = command.start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(output).isZero();
            assertThat(output).contains("CLEVER_LLM_USAGE_ATTRIBUTION_KEY").doesNotContain("invalid-test-secret!");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class Startup {
        public static void main(String[] args) {
            try {
                LlmOidcCallers.fromSystem(null, null);
                System.out.println("Invalid attribution key was accepted");
            } catch (IllegalArgumentException invalid) {
                System.out.println(invalid.getMessage());
            }
        }
    }
}
