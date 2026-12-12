package icu.funkye.clever.llm;

import java.util.regex.Pattern;

/** Team-scoped usage pseudonyms. Neither caller authentication nor billing depends on these fields. */
public record LlmUsageAttribution(String userKey, String issuerKey, String mappingKey) {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public LlmUsageAttribution {
        if (userKey == null
                || !DIGEST.matcher(userKey).matches()
                || issuerKey != null && !DIGEST.matcher(issuerKey).matches()
                || mappingKey != null
                        && (issuerKey == null || !DIGEST.matcher(mappingKey).matches()))
            throw new IllegalArgumentException("Invalid usage attribution");
    }

    @Override
    public String toString() {
        return "LlmUsageAttribution[redacted]";
    }
}
