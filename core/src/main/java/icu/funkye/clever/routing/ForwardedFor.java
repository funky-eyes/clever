package icu.funkye.clever.routing;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Strict IP-literal handling for the de-facto X-Forwarded-For header. */
public final class ForwardedFor {
    private static final int MAX_XFF_CHARS = 2_048;
    private static final int MAX_XFF_HOPS = 32;
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9A-Fa-f:.]+");

    private ForwardedFor() {}

    /**
     * Select the first globally reachable address from left to right, then fall back to the leftmost private address.
     * A forwarded chain is trusted only when the socket peer itself is private.
     */
    public static String clientAddress(GatewayRequest request) {
        String peerIp = socketPeerAddress(request);
        List<String> forwardedValues = request.headerValues("x-forwarded-for");
        if (forwardedValues.isEmpty() || peerIp == null || !isInternalAddress(peerIp)) return peerIp;

        List<String> chain = parseChain(forwardedValues);
        if (chain == null || chain.isEmpty()) return null;
        for (String address : chain) {
            if (isPublicAddress(address)) return address;
        }
        for (String address : chain) {
            if (isInternalAddress(address)) return address;
        }
        return null;
    }

    /** Build the outbound chain by appending the immediate socket peer that connected to Clever. */
    public static String appendImmediatePeerAddress(List<String> forwardedValues, SocketAddress remoteAddress) {
        String peerIp = socketPeerAddress(remoteAddress);
        if (peerIp == null) return null;
        if (forwardedValues.isEmpty()) return peerIp;

        List<String> chain = parseChain(forwardedValues);
        if (chain == null || chain.isEmpty()) return peerIp;
        chain.add(peerIp);
        return String.join(", ", chain);
    }

    public static boolean isInternalAddress(String literal) {
        InetAddress address = parseAddress(literal);
        if (address == null || address.isAnyLocalAddress() || address.isMulticastAddress()) return false;
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()) return true;

        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return (first == 100 && second >= 64 && second <= 127) || (first == 169 && second == 254);
        }
        if (bytes.length == 16) {
            // IPv6 unique-local addresses are fc00::/7.
            return (Byte.toUnsignedInt(bytes[0]) & 0xfe) == 0xfc;
        }
        return false;
    }

    /** Whether the address is a globally reachable unicast address rather than a private or special-use IP. */
    public static boolean isPublicAddress(String literal) {
        InetAddress address = parseAddress(literal);
        if (address == null
                || isInternalAddress(literal)
                || address.isAnyLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }

        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            int third = Byte.toUnsignedInt(bytes[2]);
            int fourth = Byte.toUnsignedInt(bytes[3]);
            if (first == 0 || first >= 224) return false;
            if (first == 192 && second == 0 && third == 0) return fourth == 9 || fourth == 10;
            if (first == 192 && second == 88 && third == 99) return false;
            if (first == 192 && second == 0 && third == 2) return false;
            if (first == 198 && (second == 18 || second == 19)) return false;
            if (first == 198 && second == 51 && third == 100) return false;
            if (first == 203 && second == 0 && third == 113) return false;
            return true;
        }

        // Global unicast is allocated from 2000::/3. Exclude the registered documentation,
        // benchmarking and protocol-assignment ranges that are not globally reachable.
        if ((Byte.toUnsignedInt(bytes[0]) & 0xe0) != 0x20) return false;
        if (startsWith(bytes, 0x20, 0x01, 0x0d, 0xb8) || matchesPrefix(bytes, 20, 0x3f, 0xff, 0x00)) return false;
        if (startsWith(bytes, 0x20, 0x01, 0x00, 0x02, 0x00, 0x00)) return false;
        if (matchesPrefix(bytes, 23, 0x20, 0x01, 0x00) && !isGloballyReachableProtocolAssignment(bytes)) return false;
        return true;
    }

    private static String socketPeerAddress(GatewayRequest request) {
        return socketPeerAddress(request.remoteAddress());
    }

    private static String socketPeerAddress(SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress socketAddress)) return null;
        InetAddress address = socketAddress.getAddress();
        return address == null ? null : canonicalAddress(address);
    }

    private static List<String> parseChain(List<String> values) {
        int totalLength = 0;
        List<String> addresses = new ArrayList<>();
        for (String value : values) {
            if (value == null) return null;
            totalLength += value.length();
            if (totalLength > MAX_XFF_CHARS) return null;
            String[] parts = value.split(",", -1);
            for (String part : parts) {
                if (addresses.size() >= MAX_XFF_HOPS) return null;
                InetAddress parsed = parseAddress(trimOws(part));
                if (parsed == null) return null;
                addresses.add(canonicalAddress(parsed));
            }
        }
        return addresses;
    }

    private static InetAddress parseAddress(String input) {
        if (input == null || input.isEmpty()) return null;
        String value = input;
        if (value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
            value = value.substring(1, value.length() - 1);
        }

        // Parse IPv4 strictly to avoid InetAddress's legacy shorthand and octal forms.
        if (value.indexOf(':') < 0) {
            String[] parts = value.split("\\.", -1);
            if (parts.length != 4) return null;
            byte[] bytes = new byte[4];
            for (int index = 0; index < parts.length; index++) {
                String part = parts[index];
                if (part.isEmpty() || (part.length() > 1 && part.charAt(0) == '0')) return null;
                int octet = 0;
                for (int digit = 0; digit < part.length(); digit++) {
                    char character = part.charAt(digit);
                    if (character < '0' || character > '9') return null;
                    octet = octet * 10 + character - '0';
                    if (octet > 255) return null;
                }
                bytes[index] = (byte) octet;
            }
            try {
                return InetAddress.getByAddress(bytes);
            } catch (UnknownHostException impossible) {
                return null;
            }
        }

        if (!IPV6_LITERAL.matcher(value).matches()) return null;
        try {
            // A colon-containing literal cannot trigger a hostname lookup.
            return InetAddress.getByName(value);
        } catch (UnknownHostException invalid) {
            return null;
        }
    }

    private static String canonicalAddress(InetAddress address) {
        return address.getHostAddress().toLowerCase(Locale.ROOT);
    }

    private static boolean isGloballyReachableProtocolAssignment(byte[] bytes) {
        // IANA marks 2001::/23 as protocol-assignment space except for these more-specific
        // globally reachable service/anycast allocations.
        if (startsWith(bytes, 0x20, 0x01, 0x00, 0x01)) {
            for (int index = 4; index < bytes.length - 1; index++) {
                if (bytes[index] != 0) return false;
            }
            return bytes[15] == 1 || bytes[15] == 2 || bytes[15] == 3;
        }
        return startsWith(bytes, 0x20, 0x01, 0x00, 0x03)
                || startsWith(bytes, 0x20, 0x01, 0x00, 0x04, 0x01, 0x12)
                || matchesPrefix(bytes, 28, 0x20, 0x01, 0x00, 0x20)
                || matchesPrefix(bytes, 28, 0x20, 0x01, 0x00, 0x30);
    }

    private static boolean matchesPrefix(byte[] address, int prefixBits, int... prefix) {
        int fullBytes = prefixBits / Byte.SIZE;
        int remainingBits = prefixBits % Byte.SIZE;
        if (address.length < prefix.length || prefix.length < fullBytes + (remainingBits == 0 ? 0 : 1)) return false;
        for (int index = 0; index < fullBytes; index++) {
            if (Byte.toUnsignedInt(address[index]) != prefix[index]) return false;
        }
        if (remainingBits == 0) return true;
        int mask = 0xff << (Byte.SIZE - remainingBits) & 0xff;
        return (Byte.toUnsignedInt(address[fullBytes]) & mask) == (prefix[fullBytes] & mask);
    }

    private static boolean startsWith(byte[] address, int... prefix) {
        if (address.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) {
            if (Byte.toUnsignedInt(address[index]) != prefix[index]) return false;
        }
        return true;
    }

    private static String trimOws(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) start++;
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) end--;
        return value.substring(start, end);
    }
}
