package icu.funkye.clever.registry;

import java.util.Locale;

/** Persisted Gateway catalog behavior, independent of transport and authentication. */
public enum GatewayMode {
    CATALOG("catalog"),
    DIRECT_PROXY("direct_proxy");

    private final String wireValue;

    GatewayMode(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static GatewayMode parse(String value) {
        if (value == null || value.isBlank()) return CATALOG;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "catalog" -> CATALOG;
            case "direct_proxy" -> DIRECT_PROXY;
            default -> throw new IllegalArgumentException("Invalid gateway_mode");
        };
    }
}
