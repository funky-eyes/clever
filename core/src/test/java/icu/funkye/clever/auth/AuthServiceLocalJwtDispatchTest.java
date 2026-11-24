package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Prevent failed Clever HS256 JWTs from crossing into external OIDC verification. */
class AuthServiceLocalJwtDispatchTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    @Test
    void recognizesLocalAlgorithmWithoutTrustingUnverifiedClaims() throws Exception {
        String local = jwtHeader("HS256");
        String external = jwtHeader("RS256");
        assertThat(AuthService.isLocalJwtAlgorithm(local)).isTrue();
        assertThat(AuthService.isLocalJwtAlgorithm(external)).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm(jwtHeader("none"))).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm(jwtHeader("hs256"))).isFalse();
    }

    @Test
    void malformedAndOversizedHeadersCannotBypassDispatchBounds() {
        assertThat(AuthService.isLocalJwtAlgorithm(null)).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm("")).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm("invalid")).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm("%%%..")).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm("A".repeat(65_537))).isFalse();
        assertThat(AuthService.isLocalJwtAlgorithm(
                        B64.encodeToString("x".repeat(2050).getBytes(StandardCharsets.UTF_8)) + ".e30.sig"))
                .isFalse();
    }

    private static String jwtHeader(String algorithm) throws Exception {
        String header = B64.encodeToString(JSON.writeValueAsBytes(
                JSON.createObjectNode().put("alg", algorithm).put("typ", "JWT")));
        return header + ".e30.signature";
    }
}
