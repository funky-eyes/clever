package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

final class OpenAiChatContent {
    private static final Set<String> TEXT = Set.of("type", "text");
    private static final Set<String> IMAGE = Set.of("type", "image_url");
    private static final Set<String> IMAGE_URL = Set.of("url", "detail");
    private static final Set<String> DETAILS = Set.of("auto", "low", "high");
    private static final Set<String> AUDIO = Set.of("type", "input_audio");
    private static final Set<String> INPUT_AUDIO = Set.of("data", "format");
    private static final Set<String> AUDIO_FORMATS = Set.of("wav", "mp3");
    private static final List<String> DATA_PREFIXES = List.of(
            "data:image/jpeg;base64,", "data:image/png;base64,", "data:image/webp;base64,", "data:image/gif;base64,");

    private OpenAiChatContent() {}

    static boolean valid(JsonNode content, boolean allowMedia) {
        return content.isTextual() || validParts(content, allowMedia);
    }

    static boolean hasAudio(JsonNode messages) {
        for (var message : messages)
            for (var part : message.path("content")) if (textEquals(part.path("type"), "input_audio")) return true;
        return false;
    }

    private static boolean validParts(JsonNode content, boolean allowMedia) {
        if (!content.isArray() || content.isEmpty()) return false;
        for (var part : content) {
            var type = part.path("type");
            if (!part.isObject() || !type.isTextual()) return false;
            boolean valid =
                    switch (type.textValue()) {
                        case "text" ->
                            TEXT.containsAll(part.propertyNames())
                                    && part.path("text").isTextual();
                        case "image_url" ->
                            allowMedia && IMAGE.containsAll(part.propertyNames()) && validImage(part.path("image_url"));
                        case "input_audio" ->
                            allowMedia
                                    && AUDIO.containsAll(part.propertyNames())
                                    && validAudio(part.path("input_audio"));
                        default -> false;
                    };
            if (!valid) return false;
        }
        return true;
    }

    private static boolean validAudio(JsonNode audio) {
        var data = audio.path("data");
        var format = audio.path("format");
        return audio.isObject()
                && INPUT_AUDIO.equals(audio.propertyNames())
                && data.isTextual()
                && format.isTextual()
                && AUDIO_FORMATS.contains(format.textValue())
                && validBase64(data.textValue(), 0);
    }

    private static boolean validImage(JsonNode image) {
        return image.isObject()
                && IMAGE_URL.containsAll(image.propertyNames())
                && validImageUrl(image.path("url"), image.get("detail"), false);
    }

    static boolean validImageUrl(JsonNode value, JsonNode detail, boolean inlineOnly) {
        if (!value.isTextual() || detail != null && (!detail.isTextual() || !DETAILS.contains(detail.textValue())))
            return false;

        String url = value.textValue();
        for (String prefix : DATA_PREFIXES) {
            if (url.startsWith(prefix)) return validBase64(url, prefix.length());
        }
        return !inlineOnly && https(url);
    }

    /** Parse syntax only. The provider owns any image retrieval and decoding. */
    static boolean https(String url) {
        if (!url.regionMatches(true, 0, "https://", 0, 8)) return false;
        try {
            URI uri = new URI(url);
            int port = uri.getPort();
            return uri.getHost() != null
                    && uri.getRawUserInfo() == null
                    && uri.getRawFragment() == null
                    && port != 0
                    && port <= 65_535;
        } catch (URISyntaxException ignored) {
            return false;
        }
    }

    /** Check the data URL in place, including padding, within the already bounded request. */
    static boolean validBase64(String url, int offset) {
        int end = url.length();
        int length = end - offset;
        if (length == 0 || (length & 3) != 0) return false;
        if (url.charAt(end - 1) == '=') {
            end--;
            if (url.charAt(end - 1) == '=') end--;
        }
        for (int i = offset; i < end; i++) {
            char c = url.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '+' || c == '/'))
                return false;
        }
        return true;
    }
}
