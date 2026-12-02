package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpHeaders;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class OpenAiFilesWire {
    private static final Set<String> PURPOSES =
            Set.of("assistants", "batch", "fine-tune", "vision", "user_data", "evals");
    private static final Set<String> STATUS = Set.of("uploaded", "processed", "error");
    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9_-]{1,255}");
    private static final Pattern PUBLIC_ID = Pattern.compile("file-[0-9a-f]{32}");

    private OpenAiFilesWire() {}

    record Upload(String filename, String purpose, int size, ContentType type) {}

    static Upload upload(GatewayRequest request, int limit) {
        var form = LlmMultipartForm.parse(request.body(), request.headerValues("content-type"), limit);
        var seen = new HashSet<String>();
        LlmMultipartForm.Part file = null;
        String purpose = null;
        for (var part : form.parts()) {
            if (!seen.add(part.name())) throw Failure.invalid(part.name(), "Duplicate file upload field.");
            switch (part.name()) {
                case "purpose" -> {
                    purpose = form.text(part, 32);
                    if (!PURPOSES.contains(purpose)) throw Failure.invalid("purpose", "Unsupported file purpose.");
                }
                case "file" -> {
                    file = part;
                    if (file.filename() == null
                            || file.filename().contains("/")
                            || file.filename().contains("\\")
                            || file.filename().equals(".")
                            || file.filename().equals(".."))
                        throw Failure.invalid("file", "Expected a file with a plain filename.");
                }
                case "expires_after[anchor]" -> {
                    if (!"created_at".equals(form.text(part, 16))) throw invalidExpiry();
                }
                case "expires_after[seconds]" -> {
                    if (!decimalInRange(form.text(part, 7), 3600, 2592000)) throw invalidExpiry();
                }
                default -> throw Failure.invalid(null, "Unsupported file upload field.");
            }
        }
        if (file == null || purpose == null) throw Failure.invalid(null, "File and purpose are required.");
        if (seen.contains("expires_after[anchor]") != seen.contains("expires_after[seconds]")) throw invalidExpiry();
        var type = ContentType.create(
                "multipart/form-data",
                new BasicNameValuePair("boundary", form.entityType().getParameter("boundary")));
        return new Upload(file.filename(), purpose, file.size(), type);
    }

    private static Failure invalidExpiry() {
        return Failure.invalid("expires_after", "Expected created_at and an expiry between 3600 and 2592000 seconds.");
    }

    record Listing(String purpose, String after, boolean ascending, int limit) {}

    static Listing listing(GatewayRequest request) {
        Map<String, java.util.List<String>> query;
        try {
            query = request.queryParams();
        } catch (IllegalArgumentException invalid) {
            throw Failure.invalid(null, "Invalid file list query.");
        }
        if (!Set.of("after", "limit", "purpose", "order").containsAll(query.keySet())
                || query.values().stream().anyMatch(values -> values.size() != 1)) {
            throw Failure.invalid(null, "Invalid file list query.");
        }
        String after = query.containsKey("after") ? query.get("after").getFirst() : null;
        if (after != null && !publicId(after)) throw Failure.invalid("after", "Invalid file cursor.");
        String order = query.containsKey("order") ? query.get("order").getFirst() : "desc";
        if (!order.equals("asc") && !order.equals("desc")) throw Failure.invalid("order", "Expected asc or desc.");
        String limit = query.containsKey("limit") ? query.get("limit").getFirst() : "10000";
        if (!decimalInRange(limit, 1, 10000)) throw Failure.invalid("limit", "Expected a limit from 1 to 10000.");
        String purpose = query.containsKey("purpose") ? query.get("purpose").getFirst() : null;
        if (purpose != null && (purpose.isBlank() || purpose.length() > 32))
            throw Failure.invalid("purpose", "Invalid purpose.");
        return new Listing(purpose, after, order.equals("asc"), Integer.parseInt(limit));
    }

    private static boolean decimalInRange(String raw, int min, int max) {
        if (raw.isEmpty() || raw.length() > 7 || !raw.chars().allMatch(c -> c >= '0' && c <= '9')) return false;
        int value = Integer.parseInt(raw);
        return value >= min && value <= max;
    }

    static boolean publicId(String id) {
        return id != null && PUBLIC_ID.matcher(id).matches();
    }

    static String upstreamId(String id) {
        if (id == null || !PROVIDER_ID.matcher(id).matches()) throw Failure.provider();
        return id;
    }

    record Metadata(String upstreamId, long createdAt, String status, Long expiresAt) {}

    static Metadata metadata(ObjectNode body, String filename, String purpose, long bytes) {
        return metadata(body, filename, purpose, bytes, false);
    }

    static Metadata metadata(ObjectNode body, String filename, String purpose, long bytes, boolean azure) {
        if (!"file".equals(body.path("object").textValue())
                || !filename.equals(body.path("filename").textValue())
                || !purpose.equals(body.path("purpose").textValue())) throw Failure.provider();
        var size = body.path("bytes");
        if (!size.isNull() && !(azure && size.isMissingNode()) && (!nonnegativeLong(size) || size.longValue() != bytes))
            throw Failure.provider();
        var created = body.path("created_at");
        if (!nonnegativeLong(created)) throw Failure.provider();
        var statusField = body.get("status");
        if (statusField != null && !statusField.isNull() && !statusField.isTextual()) throw Failure.provider();
        String status = statusField == null ? null : statusField.stringValue(null);
        if (azure && ("pending".equals(status) || "running".equals(status))) status = "uploaded";
        if (status != null && !STATUS.contains(status)) throw Failure.provider();
        var expiry = body.get("expires_at");
        if (expiry != null
                && !expiry.isNull()
                && (!nonnegativeLong(expiry) || expiry.longValue() < created.longValue())) throw Failure.provider();
        return new Metadata(
                upstreamId(body.path("id").textValue()),
                created.longValue(),
                status,
                expiry == null || expiry.isNull() ? null : expiry.longValue());
    }

    private static boolean nonnegativeLong(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0;
    }

    static ObjectNode json(LlmFileStore.Entry entry, String status, Long expiresAt) {
        var body = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", entry.id())
                .put("object", "file")
                .put("filename", entry.filename())
                .put("purpose", entry.purpose())
                .put("bytes", entry.bytes())
                .put("created_at", entry.createdAt());
        if (status != null) body.put("status", status);
        if (expiresAt != null) body.put("expires_at", expiresAt.longValue());
        return body;
    }

    static int contentLength(HttpHeaders headers, int expected) {
        var encodings = headers.allValues("content-encoding");
        if (!encodings.isEmpty() && (encodings.size() != 1 || !"identity".equalsIgnoreCase(encodings.getFirst())))
            throw Failure.provider();
        var lengths = headers.allValues("content-length");
        if (!lengths.isEmpty()) {
            if (lengths.size() != 1 || !lengths.getFirst().chars().allMatch(c -> c >= '0' && c <= '9'))
                throw Failure.provider();
            try {
                if (Integer.parseInt(lengths.getFirst()) != expected) throw Failure.provider();
            } catch (NumberFormatException invalid) {
                throw Failure.provider();
            }
        }
        return expected;
    }
}
