package icu.funkye.clever.registry;

import java.util.Locale;

public enum Visibility {
    PUBLIC,
    PRIVATE,
    TEAM;

    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Visibility parse(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("visibility is required");
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
