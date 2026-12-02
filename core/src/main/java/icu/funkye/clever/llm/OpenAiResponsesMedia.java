package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheRemoteMediaClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.IMAGE;
import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.PDF;

/** Validates inline media before model selection. Decoding and interpretation belong to the upstream model. */
final class OpenAiResponsesMedia {
    private static final int MAX_INLINE_PARTS = 16;
    private static final int MAX_REMOTE_PARTS = 4;
    private static final int MAX_REMOTE_PART_BYTES = 512 * 1024;
    private static final long REMOTE_BUDGET_NANOS = Duration.ofSeconds(3).toNanos();
    private static final String PDF_PREFIX = "data:application/pdf;base64,";
    private static final Set<String> PDF_FIELDS = Set.of("type", "file_data", "filename", "detail");
    private static final Set<String> PDF_REMOTE = Set.of("type", "file_id", "filename", "detail");
    private static final Set<String> PDF_HANDLE = Set.of("type", "file_id", "detail");
    private static final Set<String> PDF_DETAILS = Set.of("auto", "low", "high");
    private static final Set<String> NESTED_AUDIO = Set.of("type", "input_audio");
    private static final Set<String> FLAT_AUDIO = Set.of("type", "data", "format");
    private static final String SNAPSHOT = "(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?";
    private static final Pattern CHAT_AUDIO_MODEL =
            Pattern.compile("(?:gpt-audio(?:-1\\.5|-mini)?|gpt-4o(?:-mini)?-audio-preview)" + SNAPSHOT);
    private static final Pattern PDF_MODEL =
            Pattern.compile("(?:gpt-4o(?:-mini)?|gpt-4\\.1(?:-mini|-nano)?|gpt-5(?:\\.[1-9][0-9]*)?(?:-mini|-nano)?"
                    + "|gpt-6\\.2-astra|o1|o3|o4-mini)" + SNAPSHOT);

    private OpenAiResponsesMedia() {}

    record Input(
            boolean image,
            boolean audio,
            boolean pdf,
            boolean pdfDetail,
            List<String> fileIds,
            long inlinePdfBytes,
            int remoteParts) {
        static final Input EMPTY = new Input(false, false, false, false, List.of(), 0, 0);

        Input withPdfBytes(long bytes) {
            return new Input(image, audio, pdf, pdfDetail, fileIds, bytes, remoteParts);
        }

        boolean any() {
            return image || audio || pdf;
        }

        boolean supports(String adapter, String model, String baseUrl, boolean bridge) {
            if (remoteParts > 0 && !LlmRegistry.openAiChatWire(adapter)) return false;
            if (audio)
                return bridge
                        && !image
                        && !pdf
                        && LlmRegistry.openAiChatWire(adapter)
                        && CHAT_AUDIO_MODEL.matcher(model).matches()
                        && (!AzureOpenAi.ADAPTER.equals(adapter) || azureV1(baseUrl));
            return !pdf || "openai".equals(adapter) && PDF_MODEL.matcher(model).matches() && (!bridge || !pdfDetail);
        }
    }

    private static boolean azureV1(String baseUrl) {
        try {
            return "v1".equals(AzureOpenAi.version(URI.create(baseUrl)));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static final class Validation {
        private boolean image;
        private boolean audio;
        private boolean pdf;
        private boolean pdfDetail;
        private int inlineParts;
        private final List<String> fileIds = new ArrayList<>();
        private long inlinePdfBytes;
        private int remoteParts;
        private final BiPredicate<String, ApacheRemoteMediaClient.Kind> allowRemote;

        Validation(BiPredicate<String, ApacheRemoteMediaClient.Kind> allowRemote) {
            this.allowRemote = allowRemote;
        }

        boolean inputPart(JsonNode part) {
            if (!(part instanceof ObjectNode object)) return false;
            switch (part.path("type").asText("")) {
                case "input_image" -> {
                    var url = part.path("image_url");
                    if (!Set.of("type", "image_url", "detail").containsAll(part.propertyNames())
                            || !OpenAiChatContent.validImageUrl(url, part.get("detail"), false)) return false;
                    if (OpenAiChatContent.https(url.textValue())) remote(url.textValue(), IMAGE);
                    image = true;
                    return true;
                }
                case "input_audio" -> {
                    var members = part.propertyNames();
                    boolean flat = FLAT_AUDIO.equals(members);
                    if ((!flat && !NESTED_AUDIO.equals(members)) || !OpenAiChatContent.validAudio(audioPayload(part)))
                        throw Failure.invalid("input", "Expected inline Base64 audio with wav or mp3 format.");
                    if (flat) {
                        var nested = audioPayload(part);
                        object.remove("data");
                        object.remove("format");
                        object.set("input_audio", nested);
                    }
                    audio = true;
                }
                case "input_file" -> {
                    var fileId = part.get("file_id");
                    if (fileId != null && fileId.isTextual() && OpenAiChatContent.https(fileId.textValue())) {
                        var filename = part.get("filename");
                        if (!PDF_REMOTE.containsAll(part.propertyNames())
                                || !validDetail(part.get("detail"))
                                || filename != null && (!filename.isTextual() || !validFilename(filename.textValue())))
                            throw Failure.invalid("input", "Expected a PDF URL and optional PDF filename.");
                        remote(fileId.textValue(), PDF);
                    } else if (fileId != null) {
                        if (!PDF_HANDLE.containsAll(part.propertyNames()) || !validDetail(part.get("detail")))
                            throw Failure.invalid("input", "Expected a PDF file handle without inline data or a URL.");
                        if (!fileId.isTextual() || !OpenAiFilesWire.publicId(fileId.textValue()))
                            throw OpenAiFiles.notFound();
                        fileIds.add(fileId.textValue());
                    } else {
                        if (!validPdf(part))
                            throw Failure.invalid("input", "Expected an inline application/pdf Base64 file.");
                        inlinePdfBytes += pdfBytes(part.get("file_data").textValue());
                    }
                    pdf = true;
                    pdfDetail |= part.has("detail");
                }
                default -> {
                    return false;
                }
            }
            if (++inlineParts > MAX_INLINE_PARTS)
                throw Failure.invalid("input", "Expected at most 16 audio or PDF parts.");
            return true;
        }

        private void remote(String url, ApacheRemoteMediaClient.Kind kind) {
            if (!allowRemote.test(url, kind) || ++remoteParts > MAX_REMOTE_PARTS)
                throw Failure.invalid("input", "Remote media URL is not allowed or there are too many remote parts.");
        }

        Input result() {
            return new Input(image, audio, pdf, pdfDetail, List.copyOf(fileIds), inlinePdfBytes, remoteParts);
        }
    }

    static OpenAiResponses.Request hydrate(
            OpenAiResponses.Request request,
            ApacheRemoteMediaClient downloads,
            int requestLimit,
            long requestDeadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        var body = request.body().deepCopy();
        int bytes = JSON.writeValueAsBytes(body).length;
        var media = request.media();
        long pdfBytes = media.inlinePdfBytes();
        long deadline = System.nanoTime() + REMOTE_BUDGET_NANOS;
        if (requestDeadline - deadline < 0) deadline = requestDeadline;
        for (var message : body.path("input")) {
            for (var part : message.path("content")) {
                if (!(part instanceof ObjectNode object)) continue;
                var kind =
                        switch (part.path("type").stringValue("")) {
                            case "input_image" -> IMAGE;
                            case "input_file" -> PDF;
                            default -> null;
                        };
                if (kind == null) continue;
                String field = kind == IMAGE ? "image_url" : "file_id";
                String url = part.path(field).stringValue("");
                if (!OpenAiChatContent.https(url)) continue;
                int allowance = Math.min(MAX_REMOTE_PART_BYTES, (requestLimit - bytes - 64) / 4 * 3);
                if (kind == PDF) allowance = (int) Math.min(allowance, OpenAiResponsesFiles.MAX_PDF_BYTES - pdfBytes);
                if (allowance <= 0) throw Failure.tooLarge();
                ApacheRemoteMediaClient.Media fetched;
                try {
                    fetched = downloads.fetch(url, kind, deadline, allowance, abort, recheck::run);
                } catch (IOException e) {
                    throw new Failure(
                            502,
                            "server_error",
                            kind == IMAGE ? "remote_image_unavailable" : "remote_file_unavailable",
                            "input",
                            "The remote media could not be downloaded.");
                }
                String inline = "data:" + fetched.type() + ";base64,"
                        + Base64.getEncoder().encodeToString(fetched.bytes());
                if (kind == IMAGE) {
                    object.put(field, inline);
                } else {
                    object.remove(field);
                    object.put("file_data", inline);
                    pdfBytes += fetched.bytes().length;
                }
                bytes += inline.length();
            }
        }
        if (JSON.writeValueAsBytes(body).length > requestLimit) throw Failure.tooLarge();
        return new OpenAiResponses.Request(
                body,
                request.stream(),
                request.tools(),
                request.bridgeTools(),
                new Input(media.image(), media.audio(), media.pdf(), media.pdfDetail(), media.fileIds(), pdfBytes, 0),
                request.originalEffort());
    }

    private static JsonNode audioPayload(JsonNode part) {
        if (part.has("input_audio")) return part.get("input_audio");
        var nested = JSON.createObjectNode();
        nested.set("data", part.get("data"));
        nested.set("format", part.get("format"));
        return nested;
    }

    private static boolean validPdf(JsonNode part) {
        if (!PDF_FIELDS.containsAll(part.propertyNames())) return false;
        if (!validDetail(part.get("detail"))) return false;
        var name = part.get("filename");
        if (name != null && (!name.isTextual() || !validFilename(name.textValue()))) return false;
        var data = part.path("file_data");
        if (!data.isTextual()) return false;
        String value = data.textValue();
        int offset = PDF_PREFIX.length();
        if (!value.startsWith(PDF_PREFIX)
                || value.length() < offset + 8
                || !OpenAiChatContent.validBase64(value, offset)) return false;
        byte[] header = Base64.getDecoder().decode(value.substring(offset, offset + 8));
        return header.length >= 5
                && header[0] == '%'
                && header[1] == 'P'
                && header[2] == 'D'
                && header[3] == 'F'
                && header[4] == '-';
    }

    private static long pdfBytes(String value) {
        int padding = value.endsWith("==") ? 2 : value.endsWith("=") ? 1 : 0;
        return 3L * ((value.length() - PDF_PREFIX.length()) / 4) - padding;
    }

    private static boolean validDetail(JsonNode detail) {
        return detail == null || detail.isTextual() && PDF_DETAILS.contains(detail.textValue());
    }

    static boolean validFilename(String name) {
        return name != null
                && name.length() > 4
                && name.length() <= 255
                && name.equals(name.strip())
                && name.toLowerCase(Locale.ROOT).endsWith(".pdf")
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c));
    }
}
