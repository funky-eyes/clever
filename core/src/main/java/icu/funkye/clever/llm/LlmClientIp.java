package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.routing.GatewayRequest;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class LlmClientIp {
    static final LlmClientIp DIRECT = new LlmClientIp(List.of(), false);
    private static final String TRUSTED = "CLEVER_LLM_TRUSTED_PROXY_CIDRS";
    private static final String RECURSIVE = "CLEVER_LLM_FORWARDED_FOR_RECURSIVE";
    private static final int MAX_HEADER_CHARS = 8192;
    private static final int MAX_FORWARD_HOPS = 128;

    private final LlmIpRanges trusted;
    private final boolean recursive;

    LlmClientIp(List<String> proxyCidrs, boolean recursive) {
        this.trusted = new LlmIpRanges(proxyCidrs);
        this.recursive = recursive;
    }

    static LlmClientIp fromSystem() {
        String ranges = RuntimeSettings.getenv(TRUSTED);
        String mode = RuntimeSettings.getenv(RECURSIVE);
        boolean recursive = false;
        if (mode != null && !mode.isBlank()) {
            if ("true".equalsIgnoreCase(mode.strip())) recursive = true;
            else if (!"false".equalsIgnoreCase(mode.strip()))
                throw new IllegalArgumentException(RECURSIVE + " must be true or false.");
        }
        if (ranges == null || ranges.isBlank()) return DIRECT;
        if (ranges.length() > MAX_HEADER_CHARS) throw new IllegalArgumentException(TRUSTED + " is too large.");
        try {
            return new LlmClientIp(
                    Arrays.stream(ranges.split(",", -1)).map(String::strip).toList(), recursive);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(TRUSTED + " contains invalid IP ranges.");
        }
    }

    InetAddress resolve(GatewayRequest request) {
        if (!(request.remoteAddress() instanceof InetSocketAddress socket)) return null;
        InetAddress peer = socket.getAddress();
        if (!trusted.contains(peer)) return peer;
        var forwarded = new ArrayList<InetAddress>();
        int remainingChars = MAX_HEADER_CHARS;
        int remainingHops = MAX_FORWARD_HOPS;
        for (String header : request.headerValues("x-forwarded-for")) {
            remainingChars -= header.length() + 1;
            if (remainingChars < 0) return null;
            for (String hop : header.split(",", -1)) {
                if (--remainingHops < 0) return null;
                InetAddress address = forwardedLiteral(trimOws(hop));
                if (address != null) forwarded.add(address);
            }
        }
        if (forwarded.isEmpty()) return peer;
        if (!recursive) return forwarded.getLast();
        for (int i = forwarded.size() - 1; i >= 0; i--) {
            InetAddress address = forwarded.get(i);
            if (!trusted.contains(address)) return address;
        }
        return forwarded.getFirst();
    }

    private static InetAddress forwardedLiteral(String token) {
        InetAddress plain = LlmIpRanges.literal(token);
        if (plain != null) return plain;
        if (token.startsWith("[")) {
            int end = token.indexOf(']');
            if (end < 0 || end + 1 < token.length() && !validPortSuffix(token.substring(end + 1))) return null;
            String host = token.substring(1, end);
            return host.indexOf(':') >= 0 ? LlmIpRanges.literal(host) : null;
        }
        int colon = token.indexOf(':');
        if (colon > 0 && colon == token.lastIndexOf(':') && validPortSuffix(token.substring(colon))) {
            return LlmIpRanges.literal(token.substring(0, colon));
        }
        return null;
    }

    private static boolean validPortSuffix(String suffix) {
        if (suffix.length() < 2 || suffix.length() > 6 || suffix.charAt(0) != ':') return false;
        int port = 0;
        for (int i = 1; i < suffix.length(); i++) {
            char value = suffix.charAt(i);
            if (value < '0' || value > '9') return false;
            port = 10 * port + value - '0';
        }
        return port <= 65535;
    }

    private static String trimOws(String value) {
        int first = 0;
        int last = value.length();
        while (first < last && ows(value.charAt(first))) first++;
        while (last > first && ows(value.charAt(last - 1))) last--;
        return value.substring(first, last);
    }

    private static boolean ows(char value) {
        return value == ' ' || value == '\t';
    }
}
