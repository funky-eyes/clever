package icu.funkye.clever.roots;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Security-first ContextForge v1.0.7 root URI canonicalization and allowlisting. */
public final class RootPolicy {
    public static final int MAX_URI_LENGTH = 2048;
    public static final int MAX_NAME_LENGTH = 255;
    private static final Set<String> NETWORK_SCHEMES = Set.of("http", "https", "ws", "wss");
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of("http", 80, "https", 443, "ws", 80, "wss", 443);
    private static final Pattern BAD_PERCENT = Pattern.compile("%(?![0-9A-Fa-f]{2})");
    private static final Pattern ENCODED_SEPARATOR = Pattern.compile("%(?:2f|5c)", Pattern.CASE_INSENSITIVE);
    private static final Pattern WINDOWS_DRIVE = Pattern.compile("^/[A-Za-z]:");

    private final Set<String> allowedSchemes;
    private final boolean allowFile;
    private final List<List<String>> allowedFilePrefixes;

    public RootPolicy(Set<String> allowedSchemes, boolean allowFile, Set<String> allowedFilePrefixes) {
        this.allowedSchemes = allowedSchemes.stream()
                .map(v -> v.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.allowFile = allowFile;
        List<List<String>> prefixes = new ArrayList<>();
        for (String prefix : allowedFilePrefixes) prefixes.add(canonicalSegments(validateConfiguredPrefix(prefix)));
        this.allowedFilePrefixes = List.copyOf(prefixes);
        if (allowFile && this.allowedFilePrefixes.isEmpty()) {
            // ContextForge v1.0.7 requires explicit, non-empty prefixes whenever file:// is enabled.
            throw new IllegalArgumentException(
                    "ROOT_ALLOWED_FILE_PREFIXES must be non-empty when file roots are enabled");
        }
    }

    public RootRecord validate(String uri, String name) {
        String canonical = canonicalize(uri);
        String validName = validateName(name);
        if (validName == null || validName.isEmpty()) validName = defaultName(canonical);
        return new RootRecord(canonical, validName);
    }

    public String canonicalize(String input) {
        if (input == null || input.isEmpty()) reject("empty_uri");
        if (input.length() > MAX_URI_LENGTH) reject("uri_too_long");
        if (!input.equals(input.strip()) || hasControl(input)) reject("control_character");
        if (BAD_PERCENT.matcher(input).find()) reject("invalid_percent_encoding");
        URI uri;
        try {
            uri = new URI(input);
        } catch (URISyntaxException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:62", e);
            throw new RootValidationException("scheme_not_allowed");
        }
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isBlank()) reject("scheme_missing");
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (uri.getRawQuery() != null) reject("query_not_allowed");
        if (uri.getRawFragment() != null) reject("fragment_not_allowed");
        if (uri.getUserInfo() != null) reject("userinfo_not_allowed");
        if ("file".equals(scheme)) return canonicalizeFile(uri);
        if (!NETWORK_SCHEMES.contains(scheme)) reject("scheme_not_allowed");
        return canonicalizeNetwork(uri, scheme);
    }

    public String validateName(String name) {
        if (name == null) return null;
        if (name.length() > MAX_NAME_LENGTH) reject("name_too_long");
        if (hasControl(name)) reject("control_character");
        return name;
    }

    private String canonicalizeNetwork(URI uri, String scheme) {
        if (!allowedSchemes.contains(scheme)) reject("scheme_not_allowed");
        String host = uri.getHost();
        if (host == null || host.isBlank()) reject("network_host_missing");
        int port = uri.getPort();
        if (port < -1 || port > 65535 || port == 0) reject("network_port_invalid");
        if (port == DEFAULT_PORTS.get(scheme)) port = -1;
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        try {
            String base = new URI(scheme, null, host.toLowerCase(Locale.ROOT), port, null, null, null).toASCIIString();
            return base + asciiRawPath(path);
        } catch (URISyntaxException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:97", e);
            throw new RootValidationException("scheme_not_allowed");
        }
    }

    private String canonicalizeFile(URI uri) {
        if (!allowFile) reject("file_disabled");
        String authority = uri.getRawAuthority();
        if (authority != null && !authority.isEmpty()) reject("file_authority_not_allowed");
        String rawPath = uri.getRawPath();
        if (rawPath == null || !rawPath.startsWith("/")) reject("file_path_not_absolute");
        if (rawPath.indexOf('\\') >= 0 || WINDOWS_DRIVE.matcher(rawPath).find()) reject("file_path_unsupported");
        if (ENCODED_SEPARATOR.matcher(rawPath).find()) reject("file_path_unsafe_encoding");
        String decoded = decodePercent(rawPath);
        if (hasControl(decoded)
                || decoded.indexOf('\\') >= 0
                || WINDOWS_DRIVE.matcher(decoded).find()) reject("file_path_unsupported");
        String decodedTwice;
        try {
            decodedTwice = decodePercent(decoded);
        } catch (RootValidationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:119", e);
            throw new RootValidationException("file_path_unsafe_encoding");
        }
        if (!decodedTwice.equals(decoded)) reject("file_path_unsafe_encoding");
        if (!decoded.startsWith("/")) reject("file_path_not_absolute");
        List<String> rawSegments = rawSegments(decoded);
        if (rawSegments.contains("..")) reject("file_path_traversal");
        List<String> canonicalSegments = canonicalSegments(decoded);
        if (!underAllowedPrefix(canonicalSegments)) reject("file_path_outside_allowed_prefix");
        String canonicalPath = canonicalSegments.isEmpty() ? "/" : "/" + String.join("/", canonicalSegments);
        try {
            String raw = new URI(null, null, canonicalPath, null).toASCIIString();
            return "file://" + raw;
        } catch (URISyntaxException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:134", e);
            throw new RootValidationException("file_path_unsupported");
        }
    }

    private boolean underAllowedPrefix(List<String> path) {
        for (List<String> prefix : allowedFilePrefixes) {
            if (path.size() < prefix.size()) continue;
            if (path.subList(0, prefix.size()).equals(prefix)) return true;
        }
        return false;
    }

    private static String validateConfiguredPrefix(String prefix) {
        if (prefix == null || prefix.isBlank() || !prefix.startsWith("/")) {
            throw new IllegalArgumentException("File root prefixes must be absolute POSIX paths");
        }
        if (prefix.indexOf('\\') >= 0
                || hasControl(prefix)
                || BAD_PERCENT.matcher(prefix).find()
                || ENCODED_SEPARATOR.matcher(prefix).find()
                || WINDOWS_DRIVE.matcher(prefix).find()) {
            throw new IllegalArgumentException("Invalid file root prefix");
        }
        String decoded = decodePercent(prefix);
        String twice;
        try {
            twice = decodePercent(decoded);
        } catch (RootValidationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:164", e);
            throw new IllegalArgumentException("Invalid file root prefix", e);
        }
        if (!twice.equals(decoded) || rawSegments(decoded).contains("..")) {
            throw new IllegalArgumentException("File root prefix contains unsafe encoding or traversal");
        }
        return decoded;
    }

    private static List<String> rawSegments(String path) {
        String[] values = path.split("/", -1);
        List<String> result = new ArrayList<>();
        for (String value : values) if (!value.isEmpty()) result.add(value);
        return List.copyOf(result);
    }

    private static List<String> canonicalSegments(String path) {
        List<String> result = new ArrayList<>();
        for (String segment : rawSegments(path)) {
            if (segment.equals(".")) continue;
            if (segment.equals("..")) reject("file_path_traversal");
            result.add(segment);
        }
        return List.copyOf(result);
    }

    private static String decodePercent(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); ) {
            if (value.charAt(i) != '%') {
                out.append(value.charAt(i++));
                continue;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (i < value.length() && value.charAt(i) == '%') {
                if (i + 2 >= value.length() || hex(value.charAt(i + 1)) < 0 || hex(value.charAt(i + 2)) < 0) {
                    reject("invalid_percent_encoding");
                }
                bytes.write((hex(value.charAt(i + 1)) << 4) | hex(value.charAt(i + 2)));
                i += 3;
            }
            try {
                CharBuffer chars = StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes.toByteArray()));
                out.append(chars);
            } catch (CharacterCodingException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:214", e);
                throw new RootValidationException("file_path_unsafe_encoding");
            }
        }
        return out.toString();
    }

    private static String asciiRawPath(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            int chars = Character.charCount(cp);
            if (cp < 128) {
                out.appendCodePoint(cp);
            } else {
                byte[] bytes = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) out.append('%').append(String.format(Locale.ROOT, "%02X", b & 0xff));
            }
            i += chars;
        }
        return out.toString();
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static String defaultName(String uri) {
        try {
            String path = new URI(uri).getPath();
            if (path != null && !path.equals("/")) {
                List<String> segments = rawSegments(path);
                if (!segments.isEmpty()) return segments.getLast();
            }
        } catch (URISyntaxException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/roots/RootPolicy.java:253", ignored);
        }
        return uri;
    }

    private static boolean hasControl(String value) {
        return value.codePoints().anyMatch(c -> c < 32 || c == 127);
    }

    private static void reject(String reason) {
        throw new RootValidationException(reason);
    }
}
