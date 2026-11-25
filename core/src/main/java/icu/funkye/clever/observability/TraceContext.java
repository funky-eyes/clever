package icu.funkye.clever.observability;

import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Minimal W3C Trace Context representation used without an OpenTelemetry SDK dependency. */
public record TraceContext(String traceId, String spanId, byte traceFlags, String traceState) {
    private static final int TRACEPARENT_BASE_LENGTH = 55;
    private static final int MAX_TRACESTATE_LENGTH = 512;
    private static final int MAX_TRACESTATE_MEMBERS = 32;
    private static final int MAX_TRACESTATE_VALUE_LENGTH = 256;
    private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ZERO_SPAN_ID = "0000000000000000";

    public TraceContext {
        traceId = requireHex(traceId, 32, "traceId");
        spanId = requireHex(spanId, 16, "spanId");
        if (ZERO_TRACE_ID.equals(traceId)) throw new IllegalArgumentException("traceId must not be all zero");
        if (ZERO_SPAN_ID.equals(spanId)) throw new IllegalArgumentException("spanId must not be all zero");
        traceFlags = (byte) (traceFlags & 0x01);
        traceState = sanitizeTraceState(traceState);
    }

    public boolean sampled() {
        return (traceFlags & 0x01) != 0;
    }

    /** Emits the locally supported canonical W3C version 00 form. */
    public String traceparent() {
        return "00-" + traceId + "-" + spanId + "-" + String.format(Locale.ROOT, "%02x", traceFlags & 0x01);
    }

    public TraceContext withSpan(String childSpanId, boolean sampled) {
        return new TraceContext(traceId, childSpanId, (byte) (sampled ? 0x01 : 0x00), traceState);
    }

    /**
     * Parses W3C Trace Context. Version 00 is strict; later versions accept the common prefix and
     * ignore extension fields, then are propagated using Clever's supported version 00 form.
     */
    public static TraceContext parse(String traceparent, String tracestate) {
        if (traceparent == null || traceparent.length() < TRACEPARENT_BASE_LENGTH) return null;
        if (traceparent.charAt(2) != '-' || traceparent.charAt(35) != '-' || traceparent.charAt(52) != '-') return null;

        String versionText = traceparent.substring(0, 2);
        if (!isLowerHex(versionText) || "ff".equals(versionText)) return null;
        int version = Integer.parseInt(versionText, 16);
        if (version == 0 && traceparent.length() != TRACEPARENT_BASE_LENGTH) return null;
        if (version > 0
                && traceparent.length() > TRACEPARENT_BASE_LENGTH
                && traceparent.charAt(TRACEPARENT_BASE_LENGTH) != '-') return null;

        String traceId = traceparent.substring(3, 35);
        String spanId = traceparent.substring(36, 52);
        String flagsText = traceparent.substring(53, 55);
        if (!isLowerHex(traceId) || !isLowerHex(spanId) || !isLowerHex(flagsText)) return null;
        if (ZERO_TRACE_ID.equals(traceId) || ZERO_SPAN_ID.equals(spanId)) return null;

        int flags = Integer.parseInt(flagsText, 16) & 0x01;
        try {
            return new TraceContext(traceId, spanId, (byte) flags, tracestate);
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TraceContext.java:64", e);
            return null;
        }
    }

    private static String requireHex(String value, int length, String name) {
        Objects.requireNonNull(value, name);
        if (value.length() != length || !isLowerHex(value)) {
            throw new IllegalArgumentException(name + " must be " + length + " lowercase hex characters");
        }
        return value;
    }

    private static boolean isLowerHex(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /**
     * Validates W3C tracestate as a single header value. An invalid tracestate is discarded without
     * invalidating an otherwise valid traceparent.
     */
    static String sanitizeTraceState(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_TRACESTATE_LENGTH) return null;

        String[] members = value.split(",", -1);
        if (members.length == 0 || members.length > MAX_TRACESTATE_MEMBERS) return null;
        Set<String> keys = new HashSet<>(members.length * 2);

        for (String rawMember : members) {
            String member = trimOws(rawMember);
            if (member.isEmpty()) return null;

            int equals = member.indexOf('=');
            if (equals <= 0 || equals != member.lastIndexOf('=')) return null;
            String key = trimOws(member.substring(0, equals));
            String stateValue = trimOws(member.substring(equals + 1));

            if (!isValidTraceStateKey(key) || !isValidTraceStateValue(stateValue) || !keys.add(key)) return null;
        }
        return value;
    }

    private static boolean isValidTraceStateKey(String key) {
        int at = key.indexOf('@');
        if (at < 0) return isValidSimpleKey(key);
        if (at != key.lastIndexOf('@')) return false;

        String tenant = key.substring(0, at);
        String system = key.substring(at + 1);
        if (tenant.isEmpty() || tenant.length() > 241 || system.isEmpty() || system.length() > 14) return false;
        if (!isLowerAlphaOrDigit(tenant.charAt(0)) || !isLowerAlpha(system.charAt(0))) return false;
        return allTraceStateKeyChars(tenant, 1) && allTraceStateKeyChars(system, 1);
    }

    private static boolean isValidSimpleKey(String key) {
        if (key.isEmpty() || key.length() > 256 || !isLowerAlpha(key.charAt(0))) return false;
        return allTraceStateKeyChars(key, 1);
    }

    private static boolean allTraceStateKeyChars(String value, int start) {
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(isLowerAlphaOrDigit(c) || c == '_' || c == '-' || c == '*' || c == '/')) return false;
        }
        return true;
    }

    private static boolean isValidTraceStateValue(String value) {
        if (value.isEmpty()
                || value.length() > MAX_TRACESTATE_VALUE_LENGTH
                || value.charAt(value.length() - 1) == ' ') {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e || c == ',' || c == '=') return false;
        }
        return true;
    }

    private static boolean isLowerAlpha(char c) {
        return c >= 'a' && c <= 'z';
    }

    private static boolean isLowerAlphaOrDigit(char c) {
        return isLowerAlpha(c) || (c >= '0' && c <= '9');
    }

    private static String trimOws(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isOws(value.charAt(start))) start++;
        while (end > start && isOws(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean isOws(char c) {
        return c == ' ' || c == '\t';
    }
}
