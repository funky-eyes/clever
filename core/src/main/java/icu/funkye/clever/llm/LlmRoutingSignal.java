package icu.funkye.clever.llm;

/** Secret-free routing observations and the selected price revision used to fence admission. */
public record LlmRoutingSignal(LlmSpendStore.Pricing price, Double latencyNanos, long inFlight) {
    public enum Kind {
        CHAT,
        MESSAGES,
        COUNT,
        EMBEDDINGS,
        RESPONSES,
        DECISIONS,
        RERANK,
        SPEECH,
        IMAGE_GENERATION,
        IMAGE_EDITING,
        TRANSCRIPTION,
        TRANSLATION,
        COMPLETIONS,
        VIDEO,
        REALTIME,
        FUN_ASR,
        PASSTHROUGH
    }

    public record Attempt(
            Kind kind,
            long providerVersion,
            long leaseMillis,
            Long priceVersion,
            Boolean fallback,
            LlmSpendStore.Pricing selectedPrice,
            boolean priceCaptured,
            icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot quotas,
            icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot budgets,
            LlmUsageAttribution attribution) {
        public Attempt(
                Kind kind,
                long providerVersion,
                long leaseMillis,
                Long priceVersion,
                Boolean fallback,
                LlmSpendStore.Pricing selectedPrice,
                boolean priceCaptured,
                icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot quotas,
                icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot budgets) {
            this(
                    kind,
                    providerVersion,
                    leaseMillis,
                    priceVersion,
                    fallback,
                    selectedPrice,
                    priceCaptured,
                    quotas,
                    budgets,
                    null);
        }

        public Attempt(
                Kind kind,
                long providerVersion,
                long leaseMillis,
                Long priceVersion,
                Boolean fallback,
                LlmSpendStore.Pricing selectedPrice,
                boolean priceCaptured) {
            this(kind, providerVersion, leaseMillis, priceVersion, fallback, selectedPrice, priceCaptured, null, null);
        }

        public Attempt withQuotas(icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot quotas) {
            return new Attempt(
                    kind,
                    providerVersion,
                    leaseMillis,
                    priceVersion,
                    fallback,
                    selectedPrice,
                    priceCaptured,
                    quotas,
                    budgets,
                    attribution);
        }

        public Attempt withBudgets(icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot budgets) {
            return new Attempt(
                    kind,
                    providerVersion,
                    leaseMillis,
                    priceVersion,
                    fallback,
                    selectedPrice,
                    priceCaptured,
                    quotas,
                    budgets,
                    attribution);
        }

        public Attempt withAttribution(LlmUsageAttribution attribution) {
            if (this.attribution == attribution) return this;
            return new Attempt(
                    kind,
                    providerVersion,
                    leaseMillis,
                    priceVersion,
                    fallback,
                    selectedPrice,
                    priceCaptured,
                    quotas,
                    budgets,
                    attribution);
        }

        public Attempt(
                Kind kind,
                long providerVersion,
                long leaseMillis,
                Long priceVersion,
                Boolean fallback,
                LlmSpendStore.Pricing selectedPrice) {
            this(kind, providerVersion, leaseMillis, priceVersion, fallback, selectedPrice, true, null, null);
        }

        public Attempt(Kind kind, long providerVersion, long leaseMillis, Long priceVersion, Boolean fallback) {
            this(kind, providerVersion, leaseMillis, priceVersion, fallback, null, false, null, null);
        }

        public Attempt(Kind kind, long providerVersion, long leaseMillis, Long priceVersion) {
            this(kind, providerVersion, leaseMillis, priceVersion, null, null, false, null, null);
        }
    }
}
