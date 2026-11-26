package icu.funkye.clever.roots;

public final class RootValidationException extends IllegalArgumentException {
    private final String reasonCode;

    public RootValidationException(String reasonCode) {
        super("Root URI rejected by policy: " + reasonCode);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
