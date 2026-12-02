package icu.funkye.clever.llm;

import java.net.InetAddress;
import java.util.List;
import java.util.regex.Pattern;

final class LlmIpRanges {
    static final int MAX_RANGES = 128;
    private static final Pattern IPV4 = Pattern.compile("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]+");
    private static final Pattern PREFIX = Pattern.compile("0|[1-9][0-9]{0,2}");

    private final List<Range> ranges;

    LlmIpRanges(List<String> values) {
        if (values.size() > MAX_RANGES) throw invalid();
        ranges = values.stream().map(LlmIpRanges::range).toList();
    }

    boolean empty() {
        return ranges.isEmpty();
    }

    boolean contains(InetAddress ip) {
        if (ip == null) return false;
        byte[] address = ip.getAddress();
        for (Range range : ranges) {
            if (range.contains(address)) return true;
        }
        return false;
    }

    static InetAddress literal(String value) {
        if (value.length() > 45
                || !(value.indexOf(':') >= 0 ? IPV6 : IPV4).matcher(value).matches()) return null;
        try {
            return InetAddress.ofLiteral(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static Range range(String value) {
        if (value == null || value.length() > 64) throw invalid();
        int slash = value.indexOf('/');
        String host = slash < 0 ? value : value.substring(0, slash);
        InetAddress literal = literal(host);
        if (literal == null) throw invalid();
        byte[] address = literal.getAddress();
        int size = address.length * Byte.SIZE;
        if (slash < 0) return new Range(address, size);
        String prefix = value.substring(slash + 1);
        if (!PREFIX.matcher(prefix).matches()) throw invalid();
        int length = Integer.parseInt(prefix);
        // InetAddress canonicalizes IPv4-mapped literals to four bytes. Keep their IPv4 prefix semantics.
        if (host.indexOf(':') >= 0 && size == 32) {
            if (length < 96) throw invalid();
            length -= 96;
        }
        if (length > size) throw invalid();
        return new Range(address, length);
    }

    private record Range(byte[] network, int prefix) {
        boolean contains(byte[] address) {
            if (address.length != network.length) return false;
            int bytes = prefix / Byte.SIZE;
            for (int i = 0; i < bytes; i++) {
                if (network[i] != address[i]) return false;
            }
            int remainder = prefix % Byte.SIZE;
            int mask = 0xff << (Byte.SIZE - remainder) & 0xff;
            return remainder == 0 || ((network[bytes] ^ address[bytes]) & mask) == 0;
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected a bounded list of IPv4 or IPv6 addresses or CIDR ranges.");
    }
}
