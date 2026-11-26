package icu.funkye.clever.plugins;

/** Safe data-plane failure raised by an enforcing plugin. Internal exception details stay in logs. */
public final class PluginExecutionException extends Exception {
    public enum Kind {
        DENIED,
        TIMEOUT,
        FAILURE,
        INVALID_TRANSFORM
    }

    private final Kind kind;

    PluginExecutionException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
