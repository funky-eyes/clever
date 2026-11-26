package icu.funkye.clever.ratelimit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimitSettingsBooleanTest {
    @Test
    void rejectsTyposInsteadOfSilentlyDisablingMcpRateLimit() {
        assertThat(RateLimitSettings.parseBooleanSetting("CLEVER_MCP_RATE_LIMIT_ENABLED", null, false))
                .isFalse();
        assertThat(RateLimitSettings.parseBooleanSetting("CLEVER_MCP_RATE_LIMIT_ENABLED", " TRUE ", false))
                .isTrue();
        assertThat(RateLimitSettings.parseBooleanSetting("CLEVER_MCP_RATE_LIMIT_ENABLED", "false", true))
                .isFalse();
        for (String typo : new String[] {"treu", "yes", "1", "FALSEE"}) {
            assertThatThrownBy(
                            () -> RateLimitSettings.parseBooleanSetting("CLEVER_MCP_RATE_LIMIT_ENABLED", typo, false))
                    .as(typo)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("CLEVER_MCP_RATE_LIMIT_ENABLED must be true or false");
        }
    }
}
