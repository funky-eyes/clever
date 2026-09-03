package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LocalJwtServiceAgentTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void agentPurposeUsesDedicatedTokenUseWhileLegacyConstructorRemainsUser() throws Exception {
        LocalJwtService jwt = new LocalJwtService(Optional.of(SECRET));
        long now = Instant.now().getEpochSecond();
        ApiTokenRecord agent = new ApiTokenRecord(
                "agent-jti", "issuer-user", "finance-agent", ApiTokenPurpose.AGENT,
                Set.of("tools.execute"), Set.of("finance"), false, now, now + 3600, null);
        ApiTokenRecord legacyUser = new ApiTokenRecord(
                "user-jti", "user-1", "cli", Set.of("tools.read"), Set.of(), false,
                now, now + 3600, null);

        LocalJwtService.TokenClaims agentClaims = jwt.verify(jwt.issueApiToken(agent));
        LocalJwtService.TokenClaims userClaims = jwt.verify(jwt.issueApiToken(legacyUser));

        assertThat(agentClaims.tokenUse()).isEqualTo("agent");
        assertThat(agentClaims.permissions()).containsExactly("tools.execute");
        assertThat(agentClaims.teams()).containsExactly("finance");
        assertThat(userClaims.tokenUse()).isEqualTo("api");
        assertThat(legacyUser.purpose()).isEqualTo(ApiTokenPurpose.USER);
    }
}
