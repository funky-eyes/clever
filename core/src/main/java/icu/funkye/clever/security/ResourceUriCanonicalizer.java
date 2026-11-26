package icu.funkye.clever.security;

import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.text.Normalizer;
import java.util.Locale;

/** Pure-JDK canonicalization for resource URL policy and SSRF-adjacent hostname comparisons. */
public final class ResourceUriCanonicalizer {
    private ResourceUriCanonicalizer() {}

    public static ParsedUri parse(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        String value = rawUri.trim();
        final URI parsed;
        try {
            parsed = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:20", invalid);
            throw new IllegalArgumentException("resource URI is invalid");
        }
        String scheme = parsed.getScheme();
        if (scheme == null || scheme.isBlank())
            throw new IllegalArgumentException("resource URI must include a protocol");
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        boolean http = isHttpScheme(normalizedScheme);
        String host = canonicalHost(http ? httpHostOf(parsed) : hostOf(parsed));
        if (http && host.isEmpty()) throw new IllegalArgumentException("HTTP resource URI must include a host");
        if (http && host.length() > 253) throw new IllegalArgumentException("HTTP resource URI host is too long");
        return new ParsedUri(value, normalizedScheme, host);
    }

    public static boolean domainMatches(String rawHost, String rawCandidate) {
        String host = canonicalHost(rawHost);
        String candidate = canonicalDomain(rawCandidate);
        if (host.isEmpty() || candidate.isEmpty()) return false;
        if (host.equals(candidate)) return true;
        return !isIpLiteral(candidate) && host.endsWith("." + candidate);
    }

    /** Canonicalizes a policy domain/IP literal, rejecting endpoint syntax such as user-info or ports. */
    public static String canonicalDomain(String rawDomain) {
        if (rawDomain == null || rawDomain.isBlank()) return "";
        String domain = rawDomain.trim();
        if (domain.indexOf('@') >= 0
                || domain.indexOf('/') >= 0
                || domain.indexOf('?') >= 0
                || domain.indexOf('#') >= 0) {
            throw new IllegalArgumentException("resource policy domain must not include endpoint syntax");
        }
        rejectAmbiguousHostEncoding(domain);
        if (domain.startsWith("[")) {
            int closing = domain.indexOf(']');
            if (closing <= 0 || closing != domain.length() - 1) {
                throw new IllegalArgumentException("resource policy domain must not include a port");
            }
            requireBracketedIpv6(domain.substring(1, closing), "resource policy bracketed domain must be IPv6");
        } else {
            int firstColon = domain.indexOf(':');
            if (firstColon >= 0 && firstColon == domain.lastIndexOf(':')) {
                throw new IllegalArgumentException("resource policy domain must not include a port");
            }
        }
        return canonicalHost(domain);
    }

    public static boolean isIpLiteral(String canonicalHost) {
        if (canonicalHost == null || canonicalHost.isBlank()) return false;
        String host = canonicalHost.trim();
        if (parseStrictIpv4(host) != null) return true;
        if (host.indexOf(':') < 0) return false;
        try {
            return InetAddress.getByName(host).getAddress().length == 16;
        } catch (UnknownHostException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:77", ignored);
            return false;
        }
    }

    /** Canonicalizes host-only input. Endpoint syntax such as ports or user-info must be removed by the caller first. */
    public static String canonicalHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return "";
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        rejectAmbiguousHostEncoding(host);
        if (host.startsWith("[")) {
            int closing = host.indexOf(']');
            if (closing <= 0 || closing != host.length() - 1) {
                throw new IllegalArgumentException("resource URI host must not include endpoint syntax");
            }
            String bracketedHost = host.substring(1, closing);
            requireBracketedIpv6(bracketedHost, "resource URI bracketed host must be IPv6");
            host = bracketedHost;
        } else {
            if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
                throw new IllegalArgumentException("resource URI host is invalid");
            }
            int firstColon = host.indexOf(':');
            if (firstColon >= 0 && firstColon == host.lastIndexOf(':')) {
                throw new IllegalArgumentException("resource URI host must not include a port");
            }
        }
        if (host.endsWith("..")) throw new IllegalArgumentException("resource URI host is invalid");
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return "";

        String ipv4 = parseStrictIpv4(host);
        if (ipv4 != null) return ipv4;
        if (looksAmbiguousIpv4(host)) {
            throw new IllegalArgumentException("resource URI host contains ambiguous IPv4 syntax");
        }
        if (host.indexOf(':') >= 0) {
            rejectAmbiguousEmbeddedIpv4(host);
            try {
                InetAddress literal = InetAddress.getByName(host);
                byte[] bytes = literal.getAddress();
                if (bytes.length == 4) return ipv4(bytes);
                if (bytes.length == 16 && ipv4Mapped(bytes))
                    return ipv4(new byte[] {bytes[12], bytes[13], bytes[14], bytes[15]});
                return literal.getHostAddress().toLowerCase(Locale.ROOT);
            } catch (UnknownHostException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:124", invalid);
                throw new IllegalArgumentException("resource URI host is invalid");
            }
        }
        return canonicalDnsHost(host);
    }

    private static String canonicalDnsHost(String host) {
        String normalized = Normalizer.normalize(host, Normalizer.Form.NFC);
        final String ascii;
        try {
            ascii = IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:138", invalid);
            throw new IllegalArgumentException("resource URI host is invalid");
        }
        if (containsNonAscii(normalized)) {
            String roundTrip = Normalizer.normalize(IDN.toUnicode(ascii), Normalizer.Form.NFC)
                    .toLowerCase(Locale.ROOT);
            if (!roundTrip.equals(normalized)) {
                throw new IllegalArgumentException("resource URI host contains ambiguous IDN mapping");
            }
        }
        return ascii;
    }

    private static boolean containsNonAscii(String value) {
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) > 0x7f) return true;
        return false;
    }

    private static boolean isHttpScheme(String scheme) {
        return "http".equals(scheme) || "https".equals(scheme);
    }

    private static String httpHostOf(URI parsed) {
        String authority = parsed.getRawAuthority();
        if (authority == null || authority.isBlank()) return "";

        int firstAt = authority.indexOf('@');
        int lastAt = authority.lastIndexOf('@');
        if (firstAt != lastAt) throw new IllegalArgumentException("HTTP resource URI authority is invalid");
        if (lastAt >= 0) authority = authority.substring(lastAt + 1);
        if (authority.isBlank()) return "";

        if (authority.startsWith("[")) {
            int closing = authority.indexOf(']');
            if (closing <= 0) throw new IllegalArgumentException("HTTP resource URI authority is invalid");
            String bracketedHost = authority.substring(1, closing);
            requireBracketedIpv6(bracketedHost, "HTTP resource URI bracketed host must be IPv6");
            validateHttpPortSuffix(authority.substring(closing + 1));
            rejectAmbiguousHostEncoding(bracketedHost);
            return bracketedHost;
        }

        int firstColon = authority.indexOf(':');
        int lastColon = authority.lastIndexOf(':');
        if (firstColon != lastColon) throw new IllegalArgumentException("HTTP resource URI authority is invalid");
        String authorityHost = authority;
        if (firstColon >= 0) {
            authorityHost = authority.substring(0, firstColon);
            validateHttpPort(authority.substring(firstColon + 1));
        }
        rejectAmbiguousHostEncoding(authorityHost);
        return authorityHost;
    }

    private static void requireBracketedIpv6(String host, String message) {
        if (host == null || host.indexOf(':') < 0) throw new IllegalArgumentException(message);
    }

    private static void validateHttpPortSuffix(String suffix) {
        if (suffix.isEmpty()) return;
        if (suffix.charAt(0) != ':') throw new IllegalArgumentException("HTTP resource URI authority is invalid");
        validateHttpPort(suffix.substring(1));
    }

    private static void validateHttpPort(String port) {
        // RFC 3986 permits an empty port production and Java's HTTP URI handling treats it as unspecified.
        if (port.isEmpty()) return;
        for (int i = 0; i < port.length(); i++) {
            char ch = port.charAt(i);
            if (ch < '0' || ch > '9') throw new IllegalArgumentException("HTTP resource URI port is invalid");
        }
        try {
            if (Integer.parseInt(port) > 65_535)
                throw new IllegalArgumentException("HTTP resource URI port is invalid");
        } catch (NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:214", invalid);
            throw new IllegalArgumentException("HTTP resource URI port is invalid");
        }
    }

    private static String hostOf(URI parsed) {
        String host = parsed.getHost();
        if (host != null && !host.isBlank()) {
            rejectAmbiguousHostEncoding(host);
            return host;
        }
        String authority = parsed.getRawAuthority();
        if (authority == null || authority.isBlank()) return "";
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.startsWith("[")) {
            int closing = authority.indexOf(']');
            String bracketedHost = closing > 0 ? authority.substring(1, closing) : authority;
            rejectAmbiguousHostEncoding(bracketedHost);
            return bracketedHost;
        }
        int firstColon = authority.indexOf(':');
        int lastColon = authority.lastIndexOf(':');
        String authorityHost =
                firstColon >= 0 && firstColon == lastColon ? authority.substring(0, firstColon) : authority;
        rejectAmbiguousHostEncoding(authorityHost);
        return authorityHost;
    }

    private static void rejectAmbiguousHostEncoding(String host) {
        if (host.indexOf('%') >= 0 || host.indexOf('+') >= 0) {
            throw new IllegalArgumentException("resource URI authority contains ambiguous host encoding");
        }
    }

    private static void rejectAmbiguousEmbeddedIpv4(String host) {
        int dot = host.indexOf('.');
        if (dot < 0) return;
        int colon = host.lastIndexOf(':');
        String embedded = colon >= 0 ? host.substring(colon + 1) : host;
        if (parseStrictIpv4(embedded) == null) {
            throw new IllegalArgumentException("resource URI host contains ambiguous embedded IPv4 syntax");
        }
    }

    private static String parseStrictIpv4(String host) {
        if (!host.matches("[0-9.]+")) return null;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        int[] values = new int[4];
        for (int i = 0; i < parts.length; i++) {
            String token = parts[i];
            if (token.isEmpty() || (token.length() > 1 && token.charAt(0) == '0')) return null;
            try {
                values[i] = Integer.parseInt(token);
            } catch (NumberFormatException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:271", invalid);
                return null;
            }
            if (values[i] > 255) return null;
        }
        return values[0] + "." + values[1] + "." + values[2] + "." + values[3];
    }

    private static boolean looksAmbiguousIpv4(String host) {
        if (host.matches("[0-9.]+")) return true;
        return parseLegacyIpv4(host) != null;
    }

    private static String parseLegacyIpv4(String host) {
        if (!host.matches("[0-9a-fx.]+")) return null;
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) return null;
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            Long value = parseIpv4Number(parts[i]);
            if (value == null) return null;
            values[i] = value;
        }
        long address;
        switch (parts.length) {
            case 1 -> {
                if (values[0] > 0xffff_ffffL) return null;
                address = values[0];
            }
            case 2 -> {
                if (values[0] > 255 || values[1] > 0x00ff_ffffL) return null;
                address = (values[0] << 24) | values[1];
            }
            case 3 -> {
                if (values[0] > 255 || values[1] > 255 || values[2] > 0xffffL) return null;
                address = (values[0] << 24) | (values[1] << 16) | values[2];
            }
            case 4 -> {
                if (values[0] > 255 || values[1] > 255 || values[2] > 255 || values[3] > 255) return null;
                address = (values[0] << 24) | (values[1] << 16) | (values[2] << 8) | values[3];
            }
            default -> {
                return null;
            }
        }
        return ((address >>> 24) & 255) + "." + ((address >>> 16) & 255) + "." + ((address >>> 8) & 255) + "."
                + (address & 255);
    }

    private static Long parseIpv4Number(String token) {
        if (token == null || token.isEmpty()) return null;
        int radix = 10;
        String digits = token;
        if (token.startsWith("0x")) {
            radix = 16;
            digits = token.substring(2);
        } else if (token.length() > 1 && token.startsWith("0")) {
            radix = 8;
            digits = token.substring(1);
        }
        if (digits.isEmpty()) return 0L;
        try {
            return Long.parseLong(digits, radix);
        } catch (NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/ResourceUriCanonicalizer.java:336", invalid);
            return null;
        }
    }

    private static boolean ipv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) if (bytes[i] != 0) return false;
        return (bytes[10] & 255) == 255 && (bytes[11] & 255) == 255;
    }

    private static String ipv4(byte[] bytes) {
        return (bytes[0] & 255) + "." + (bytes[1] & 255) + "." + (bytes[2] & 255) + "." + (bytes[3] & 255);
    }

    public record ParsedUri(String raw, String scheme, String host) {}
}
