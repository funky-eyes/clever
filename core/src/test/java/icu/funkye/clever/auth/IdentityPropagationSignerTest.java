package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdentityPropagationSignerTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void signsExactAuthoritativeHeaderSetAndTarget() throws Exception {
        IdentityPropagationSigner signer =
                IdentityPropagationSigner.forTest(SECRET, Set.of("mcp.internal.example"), () -> 1_800_000_000L);
        URI target = URI.create("https://mcp.internal.example/mcp?tenant=finance");
        Map<String, String> identity = Map.of(
                "X-Clever-User-Id", "user-1",
                "X-Clever-Workload-Id", "finance-agent",
                "X-Clever-Workload-Kind", "agent");

        Map<String, String> headers = signer.authenticate(target, identity);

        assertThat(headers).containsAllEntriesOf(identity);
        assertThat(headers.get(IdentityPropagationSigner.TIMESTAMP_HEADER)).isEqualTo("1800000000");
        String canonical = IdentityPropagationSigner.canonical(target, "1800000000", identity);
        assertThat(headers.get(IdentityPropagationSigner.SIGNATURE_HEADER)).isEqualTo("v1=" + hmac(SECRET, canonical));
        assertThat(canonical)
                .contains("https://mcp.internal.example:443/mcp?tenant=finance")
                .contains("x-clever-user-id:user-1")
                .contains("x-clever-workload-id:finance-agent");
    }

    @Test
    void signingAllowlistIsAlsoDisclosureBoundary() {
        IdentityPropagationSigner signer =
                IdentityPropagationSigner.forTest(SECRET, Set.of("*.trusted.example"), () -> 1_800_000_000L);
        Map<String, String> identity = Map.of("X-Clever-User-Id", "user-1");

        assertThat(signer.disclosureAllowed(URI.create("https://mcp.trusted.example/mcp")))
                .isTrue();
        assertThat(signer.disclosureAllowed(URI.create("https://trusted.example/mcp")))
                .isFalse();
        assertThat(signer.authenticate(URI.create("https://evil.example/mcp"), identity))
                .isEmpty();
    }

    @Test
    void disabledSigningPreservesExistingPropagationBehavior() {
        IdentityPropagationSigner signer = IdentityPropagationSigner.disabled();
        Map<String, String> identity = Map.of("X-Clever-User-Id", "user-1");
        assertThat(signer.disclosureAllowed(URI.create("https://any.example/mcp")))
                .isTrue();
        assertThat(signer.authenticate(URI.create("https://any.example/mcp"), identity))
                .isEqualTo(identity);
    }

    @Test
    void rejectsWeakSecretAndMalformedWildcard() {
        assertThatThrownBy(() -> IdentityPropagationSigner.fromEnvironment(
                        Map.of(
                                IdentityPropagationSigner.SECRET_ENV,
                                "short",
                                IdentityPropagationSigner.ALLOWED_HOSTS_ENV,
                                "mcp.example"),
                        () -> 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IdentityPropagationSigner.forTest(SECRET, Set.of("*.*.example"), () -> 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String hmac(String secret, String canonical) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }
}
