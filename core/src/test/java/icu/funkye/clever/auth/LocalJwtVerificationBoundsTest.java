package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reject unbounded untrusted bearer input before base64 decoding or JSON/HMAC work. */
class LocalJwtVerificationBoundsTest {
    private static final String SECRET = "local-jwt-verification-boundary-test-secret-value";

    @Test
    void nullAndOversizedLocalBearerTokensFailClosed() {
        LocalJwtService verifier = new LocalJwtService(Optional.of(SECRET));
        assertThatThrownBy(() -> verifier.verify(null))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Malformed bearer token");

        // JWT-shaped input with a very large payload must not reach decoding or MAC verification.
        String oversized = "eyJhbGciOiJIUzI1NiJ9." + "A".repeat(65_537) + ".AA";
        assertThatThrownBy(() -> verifier.verify(oversized))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Malformed bearer token");
    }

    @Test
    void ordinarySignedLocalSessionTokenRemainsValid() throws Exception {
        LocalJwtService verifier = new LocalJwtService(Optional.of(SECRET));
        long now = Instant.now().getEpochSecond();
        String token = verifier.issueSessionToken("bounded-user", null, now - 1, now + 120);
        assertThat(token.length()).isLessThan(64 * 1024);
        LocalJwtService.TokenClaims claims = verifier.verify(token);
        assertThat(claims.subject()).isEqualTo("bounded-user");
        assertThat(claims.tokenUse()).isEqualTo("session");
    }
}
