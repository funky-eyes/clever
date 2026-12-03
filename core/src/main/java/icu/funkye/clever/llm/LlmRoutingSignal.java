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
            boolean priceCaptured) {
        public Attempt(
                Kind kind,
                long providerVersion,
                long leaseMillis,
                Long priceVersion,
                Boolean fallback,
                LlmSpendStore.Pricing selectedPrice) {
            this(kind, providerVersion, leaseMillis, priceVersion, fallback, selectedPrice, true);
        }

        public Attempt(Kind kind, long providerVersion, long leaseMillis, Long priceVersion, Boolean fallback) {
            this(kind, providerVersion, leaseMillis, priceVersion, fallback, null, false);
        }

        public Attempt(Kind kind, long providerVersion, long leaseMillis, Long priceVersion) {
            this(kind, providerVersion, leaseMillis, priceVersion, null, null, false);
        }
    }
}
