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
    private static final List<String> DATA_PREFIXES = List.of(
            "data:image/jpeg;base64,", "data:image/png;base64,", "data:image/webp;base64,", "data:image/gif;base64,");

    private OpenAiChatContent() {}

    static boolean valid(JsonNode content, boolean allowImages) {
        return content.isTextual() || validParts(content, allowImages);
    }

    private static boolean validParts(JsonNode content, boolean allowImages) {
        if (!content.isArray() || content.isEmpty()) return false;
        for (var part : content) {
            if (!part.isObject()) return false;
            var type = part.path("type");
            if (textEquals(type, "text")) {
                if (!TEXT.containsAll(part.propertyNames())
                        || !part.path("text").isTextual()) return false;
            } else if (!allowImages
                    || !textEquals(type, "image_url")
                    || !IMAGE.containsAll(part.propertyNames())
                    || !validImage(part.path("image_url"))) {
                return false;
            }
        }
        return true;
    }

    private static boolean validImage(JsonNode image) {
        if (!image.isObject()
                || !IMAGE_URL.containsAll(image.propertyNames())
                || !image.path("url").isTextual()) return false;
        var detail = image.get("detail");
        if (detail != null && (!detail.isTextual() || !DETAILS.contains(detail.textValue()))) return false;

        String url = image.get("url").textValue();
        for (String prefix : DATA_PREFIXES) {
            if (url.startsWith(prefix)) return validBase64(url, prefix.length());
        }
        return https(url);
    }

    /** Parse syntax only. The provider owns any image retrieval and decoding. */
    private static boolean https(String url) {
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
    private static boolean validBase64(String url, int offset) {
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
