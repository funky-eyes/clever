package icu.funkye.clever.llm;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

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
            String lastReason,
            Map<String, String> tags) {
        public Account {
            tags = LlmResourceTags.immutable(tags);
        }

        public Account(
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
                String lastReason) {
            this(
                    id,
                    primary,
                    version,
                    enabled,
                    hasSecret,
                    needsRotation,
                    cooldownUntilMillis,
                    lastRateLimitAtMillis,
                    rateLimitCount,
                    attempts24h,
                    inputTokens24h,
                    outputTokens24h,
                    lastReason,
                    Map.of());
        }
    }

    record Settings(String providerId, long providerVersion, List<Account> accounts) {
        public Settings {
            accounts = List.copyOf(accounts);
        }
    }

    Settings settings(String providerId) throws SQLException;

    default Settings replacePrimaryTags(String providerId, long providerVersion, Map<String, String> tags)
            throws SQLException {
        throw new UnsupportedOperationException("Provider account tags are unavailable");
    }

    Settings replaceSecondary(
            String providerId,
            long providerVersion,
            long version,
            boolean enabled,
            boolean replaceSecret,
            String secret)
            throws SQLException;

    default Settings replaceSecondary(
            String providerId,
            long providerVersion,
            long version,
            boolean enabled,
            boolean replaceSecret,
            String secret,
            Map<String, String> tags)
            throws SQLException {
        if (tags != null) throw new UnsupportedOperationException("Provider account tags are unavailable");
        return replaceSecondary(providerId, providerVersion, version, enabled, replaceSecret, secret);
    }

    static boolean supports(String adapter) {
        return "openai".equals(adapter) || "anthropic".equals(adapter);
    }

    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("The provider account is unavailable.", null, false, false);
        }
    }
}
