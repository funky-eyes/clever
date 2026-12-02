package icu.funkye.clever.llm;

import icu.funkye.clever.routing.HttpMediaTypes;
import org.apache.hc.core5.http.ContentType;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** A bounded view of an aggregated multipart/form-data body. Bytes outside a rewritten text value are preserved. */
final class LlmMultipartForm {
    private static final int MAX_PARTS = 32;
    private static final int MAX_PART_HEADER_BYTES = 4096;
    private static final int MAX_CONTENT_TYPE_BYTES = 512;
    private static final Pattern BOUNDARY = Pattern.compile("[0-9A-Za-z'()+_,./:=? -]{1,70}");

    record Part(String name, String filename, String contentType, int start, int end, int head, int nextBoundary) {
        int size() {
            return end - start;
        }
    }

    private final byte[] body;
    private final String contentType;
    private final ContentType entityType;
    private final List<Part> parts;

    private LlmMultipartForm(byte[] body, String contentType, ContentType entityType, List<Part> parts) {
        this.body = body;
        this.contentType = contentType;
        this.entityType = entityType;
        this.parts = List.copyOf(parts);
    }

    static LlmMultipartForm parse(byte[] body, List<String> contentTypes, int maxBytes) {
        if (body.length > maxBytes) throw OpenAiApi.Failure.tooLarge();
        if (contentTypes.size() != 1) throw mediaType();
        String media = contentTypes.getFirst();
        if (media.length() > MAX_CONTENT_TYPE_BYTES || !HttpMediaTypes.isMediaType(media, "multipart", "form-data"))
            throw mediaType();
        ContentType type;
        try {
            type = ContentType.parse(media);
        } catch (RuntimeException invalid) {
            throw mediaType();
        }
        String boundary = type.getParameter("boundary");
        if (boundary == null || !BOUNDARY.matcher(boundary).matches() || boundary.endsWith(" ")) throw mediaType();
        byte[] opening = ("--" + boundary + "\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] marker = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        if (!at(body, 0, opening)) throw invalidForm();
        var parts = new ArrayList<Part>();
        int cursor = opening.length;
        while (parts.size() < MAX_PARTS) {
            int head = cursor;
            Headers headers = headers(body, cursor);
            cursor = headers.end();
            int end = nextBoundary(body, cursor, marker);
            if (end < 0) throw invalidForm();
            var disposition = headers.disposition();
            if (disposition.filename() == null && !utf8TextMetadata(headers.contentType())) throw invalidForm();
            int suffix = end + marker.length;
            parts.add(new Part(
                    disposition.name(),
                    disposition.filename(),
                    mediaTypeName(headers.contentType()),
                    cursor,
                    end,
                    head,
                    suffix));
            if (crlf(body, suffix)) {
                cursor = suffix + 2;
                continue;
            }
            int trailing = suffix + 2;
            if (trailing != body.length && !(trailing + 2 == body.length && crlf(body, trailing))) throw invalidForm();
            return new LlmMultipartForm(body, media, type, parts);
        }
        throw invalidForm();
    }

    String contentType() {
        return contentType;
    }

    ContentType entityType() {
        return entityType;
    }

    List<Part> parts() {
        return parts;
    }

    byte[] prefix(Part part, int limit) {
        return Arrays.copyOfRange(body, part.start(), part.start() + Math.min(part.size(), limit));
    }

    String text(Part part, int limit) {
        if (part.filename() != null || part.size() > limit)
            throw OpenAiApi.Failure.invalid(part.name(), "Invalid multipart text field.");
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body, part.start(), part.size()))
                    .toString();
        } catch (CharacterCodingException invalid) {
            throw OpenAiApi.Failure.invalid(part.name(), "Multipart text fields must use UTF-8.");
        }
    }

    byte[] replaceText(Part part, String replacement, int maxBytes) {
        if (part.filename() != null
                || replacement == null
                || replacement.isBlank()
                || replacement.length() > 255
                || replacement.codePoints().anyMatch(LlmMultipartForm::unsafeReplacement))
            throw OpenAiApi.Failure.provider();
        byte[] updated = replacement.getBytes(StandardCharsets.UTF_8);
        long length = (long) body.length - part.size() + updated.length;
        if (length > maxBytes) throw OpenAiApi.Failure.tooLarge();
        var result = new byte[(int) length];
        System.arraycopy(body, 0, result, 0, part.start());
        System.arraycopy(updated, 0, result, part.start(), updated.length);
        System.arraycopy(body, part.end(), result, part.start() + updated.length, body.length - part.end());
        return result;
    }

    byte[] omitText(Part part) {
        // Keep the boundary label before this part and the suffix of the following boundary.
        int prefix = part.head() - 2;
        int suffix = part.nextBoundary();
        var result = new byte[prefix + body.length - suffix];
        System.arraycopy(body, 0, result, 0, prefix);
        System.arraycopy(body, suffix, result, prefix, body.length - suffix);
        return result;
    }

    private static boolean unsafeReplacement(int value) {
        return Character.isISOControl(value) || value >= 0xd800 && value <= 0xdfff;
    }

    private static int nextBoundary(byte[] body, int cursor, byte[] marker) {
        int limit = body.length - marker.length - 2;
        for (int search = cursor; search <= limit; search++) {
            if (!at(body, search, marker)) continue;
            int suffix = search + marker.length;
            if (crlf(body, suffix)) return search;
            if (body[suffix] == '-' && body[suffix + 1] == '-' && (suffix + 2 == body.length || crlf(body, suffix + 2)))
                return search;
        }
        return -1;
    }

    private static boolean at(byte[] body, int offset, byte[] expected) {
        if (offset > body.length - expected.length) return false;
        for (int index = 0; index < expected.length; index++) {
            if (body[offset + index] != expected[index]) return false;
        }
        return true;
    }

    private static boolean crlf(byte[] body, int offset) {
        return offset < body.length - 1 && body[offset] == '\r' && body[offset + 1] == '\n';
    }

    private record Headers(Disposition disposition, String contentType, int end) {}

    private static Headers headers(byte[] body, int head) {
        int limit = head + Math.min(body.length - head, MAX_PART_HEADER_BYTES);
        int cursor = head;
        Disposition disposition = null;
        String contentType = null;
        while (cursor + 1 < limit) {
            if (crlf(body, cursor)) {
                if (disposition == null) throw invalidForm();
                return new Headers(disposition, contentType, cursor + 2);
            }
            int end = cursor;
            while (end + 1 < limit && !crlf(body, end)) end++;
            if (end + 1 >= limit) throw invalidForm();
            String line = utf8Header(body, cursor, end - cursor);
            int colon = line.indexOf(':');
            if (colon <= 0) throw invalidForm();
            String name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            String value = stripOws(line.substring(colon + 1));
            if ("content-disposition".equals(name) && disposition == null) {
                disposition = disposition(value);
            } else if ("content-type".equals(name) && contentType == null) {
                if (mediaTypeName(value) == null) throw invalidForm();
                contentType = value;
            } else {
                throw invalidForm();
            }
            cursor = end + 2;
        }
        throw invalidForm();
    }

    private static String utf8Header(byte[] body, int start, int size) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body, start, size))
                    .toString();
        } catch (CharacterCodingException invalid) {
            throw invalidForm();
        }
    }

    private static boolean utf8TextMetadata(String value) {
        if (value == null) return true;
        try {
            var type = ContentType.parse(value);
            String charset = type.getParameter("charset");
            return ("text/plain".equalsIgnoreCase(type.getMimeType())
                            || "application/json".equalsIgnoreCase(type.getMimeType()))
                    && (charset == null || "utf-8".equalsIgnoreCase(charset));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static String mediaTypeName(String value) {
        if (value == null || value.length() > MAX_CONTENT_TYPE_BYTES) return null;
        int semicolon = value.indexOf(';');
        String mime = stripOws(semicolon == -1 ? value : value.substring(0, semicolon));
        int slash = mime.indexOf('/');
        if (slash <= 0 || !HttpMediaTypes.isMediaType(value, mime.substring(0, slash), mime.substring(slash + 1)))
            return null;
        return mime.toLowerCase(Locale.ROOT);
    }

    private record Disposition(String name, String filename) {}

    private static Disposition disposition(String value) {
        int cursor = tokenEnd(value, 0);
        if (!"form-data".equalsIgnoreCase(value.substring(0, cursor))) throw invalidForm();
        String name = null;
        String filename = null;
        while ((cursor = skipOws(value, cursor)) < value.length()) {
            if (value.charAt(cursor) != ';') throw invalidForm();
            int start = skipOws(value, cursor + 1);
            int end = tokenEnd(value, start);
            String parameter = value.substring(start, end).toLowerCase(Locale.ROOT);
            cursor = skipOws(value, end);
            if (cursor >= value.length() || value.charAt(cursor) != '=') throw invalidForm();
            var parsed = parameterValue(value, skipOws(value, cursor + 1));
            if ("name".equals(parameter) && name == null && !parsed.value().isEmpty()) {
                name = parsed.value();
            } else if ("filename".equals(parameter)
                    && filename == null
                    && !parsed.value().isBlank()) {
                filename = parsed.value();
            } else {
                throw invalidForm();
            }
            cursor = parsed.end();
        }
        if (name == null || name.length() > 64 || filename != null && filename.length() > 255) throw invalidForm();
        return new Disposition(name, filename);
    }

    private record Value(String value, int end) {}

    private static Value parameterValue(String input, int pos) {
        if (pos >= input.length()) throw invalidForm();
        if (input.charAt(pos) != '"') {
            int end = tokenEnd(input, pos);
            if (end == pos) throw invalidForm();
            return new Value(input.substring(pos, end), end);
        }
        StringBuilder value = new StringBuilder();
        for (int i = pos + 1; i < input.length(); i++) {
            char next = input.charAt(i);
            if (next == '"') return new Value(value.toString(), i + 1);
            if (next == '\\') {
                if (++i >= input.length()) throw invalidForm();
                next = input.charAt(i);
            }
            if (Character.isISOControl(next)) throw invalidForm();
            value.append(next);
        }
        throw invalidForm();
    }

    private static String stripOws(String value) {
        int start = skipOws(value, 0);
        int end = value.length();
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) end--;
        return value.substring(start, end);
    }

    private static int skipOws(String value, int start) {
        int end = start;
        while (end < value.length() && (value.charAt(end) == ' ' || value.charAt(end) == '\t')) end++;
        return end;
    }

    private static int tokenEnd(String value, int start) {
        int end = start;
        while (end < value.length() && token(value.charAt(end))) end++;
        return end;
    }

    private static boolean token(char ch) {
        return ch >= '0' && ch <= '9'
                || ch >= 'A' && ch <= 'Z'
                || ch >= 'a' && ch <= 'z'
                || "!#$%&'*+-.^`_|~".indexOf(ch) >= 0;
    }

    private static OpenAiApi.Failure invalidForm() {
        return OpenAiApi.Failure.invalid(null, "Invalid multipart form.");
    }

    private static OpenAiApi.Failure mediaType() {
        return new OpenAiApi.Failure(
                415,
                "invalid_request_error",
                "unsupported_media_type",
                null,
                "Expected multipart/form-data with a valid boundary.");
    }
}
