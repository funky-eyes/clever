package icu.funkye.clever.llm;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;

/** Platform-owned API key accounts and their shared routing state. */
public interface LlmProviderAccountStore {
    int MAX_COOLDOWN_MILLIS = 300_000;

    record Selection(String id, long version, boolean primary, long cooldownRemainingMillis) {}

    record Plan(boolean pooled, List<Selection> choices) {
        public Plan {
            choices = List.copyOf(choices);
        }
    }

    /** Routing candidates contain only stable account metadata. The existing credential remains the primary. */
    Plan plan(LlmRegistry.Route route) throws SQLException;

    /** Resolve the selected credential against the current provider, account generation and cooldown. */
    String secret(LlmRegistry.Route route, Selection selection, String primarySecret) throws SQLException;

    /** Extend a current account cooldown without shortening an earlier concurrent observation. */
    void limited(LlmRegistry.Route route, Selection selection, long cooldownMillis, String reason) throws SQLException;

    record Account(
            String id,
            boolean primary,
            long version,
            boolean enabled,
            boolean hasSecret,
            boolean needsRotation,
            Long cooldownUntilMillis,
            Long lastRateLimitAtMillis,
            long rateLimitCount,
            long attempts24h,
            BigDecimal inputTokens24h,
            BigDecimal outputTokens24h,
            String lastReason) {}

    record Settings(String providerId, long providerVersion, List<Account> accounts) {
        public Settings {
            accounts = List.copyOf(accounts);
        }
    }

    Settings settings(String providerId) throws SQLException;

    Settings replaceSecondary(
            String providerId,
            long providerVersion,
            long version,
            boolean enabled,
            boolean replaceSecret,
            String secret)
            throws SQLException;

    static boolean supports(String adapter) {
        return "openai".equals(adapter) || "anthropic".equals(adapter);
    }

    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("The provider account is unavailable.", null, false, false);
        }
    }
}
