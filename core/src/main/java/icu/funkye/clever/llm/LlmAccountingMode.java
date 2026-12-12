package icu.funkye.clever.llm;

import java.util.Map;

/** Startup choice for token and spend reservations. Request rates remain per gateway. */
public enum LlmAccountingMode {
    LOCAL,
    DATABASE;

    public static LlmAccountingMode from(Map<String, String> settings) {
        return switch (settings.getOrDefault("CLEVER_LLM_ACCOUNTING_MODE", "local")) {
            case "local" -> LOCAL;
            case "database" -> DATABASE;
            default -> throw new IllegalArgumentException("Expected local or database for clever.llm.accounting.mode");
        };
    }
}
