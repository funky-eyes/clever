package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Capability-specific validation for the bounded multipart image edit route. */
final class OpenAiImageEdit {
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_IMAGES = 4;
    private static final int MAX_PROMPT_BYTES = 4 * 32_000;
    private static final Pattern COMPRESSION = Pattern.compile("0|[1-9][0-9]{0,2}");
    private static final Set<String> TEXT = Set.of(
            "model",
            "prompt",
            "size",
            "quality",
            "background",
            "output_format",
            "input_fidelity",
            "n",
            "output_compression",
            "stream");

    private OpenAiImageEdit() {}

    record Request(
            LlmMultipartForm form, LlmMultipartForm.Part model, OpenAiImageGeneration.Request output, int maxBytes) {
        String alias() {
            return output.body().path("model").textValue();
        }

        ApacheLlmTransport.Request upstream(URI target, String providerModel, String providerSecret) {
            if (providerSecret == null
                    || providerSecret.isEmpty()
                    || !providerSecret.chars().allMatch(c -> c >= 33 && c <= 126)) throw Failure.provider();
            byte[] body = form.replaceText(model, providerModel, maxBytes);
            return new ApacheLlmTransport.Request(
                    target,
                    Map.of(
                            "content-type",
                            form.contentType(),
                            "accept",
                            "application/json",
                            "authorization",
                            "Bearer " + providerSecret),
                    body,
                    form.entityType());
        }

        OpenAiImageGeneration.Result response(byte[] body) {
            return OpenAiImageGeneration.response(body, output);
        }
    }

    static Request request(GatewayRequest request, int maxBytes) {
        int limit = Math.min(MAX_BODY_BYTES, maxBytes);
        var form = LlmMultipartForm.parse(request.body(), request.headerValues("content-type"), limit);
        ObjectNode options = OpenAiChatJson.JSON.createObjectNode();
        var fields = new HashSet<String>();
        LlmMultipartForm.Part model = null;
        String imageField = null;
        int imageCount = 0;
        for (var part : form.parts()) {
            String name = part.name();
            if ("image".equals(name) || "image[]".equals(name)) {
                if (imageField != null && !name.equals(imageField))
                    throw Failure.invalid("image", "Use a single image field spelling.");
                imageField = name;
                if (++imageCount > MAX_IMAGES)
                    throw Failure.invalid("image", "At most four source images are supported.");
                validateFile(form, part, false);
                continue;
            }
            if (!fields.add(name)) throw Failure.invalid(null, "Duplicate Image Editing field.");
            if ("mask".equals(name)) {
                validateFile(form, part, true);
            } else {
                if (!TEXT.contains(name)) throw Failure.invalid(null, "Unsupported Image Editing request field.");
                String value = form.text(part, "prompt".equals(name) ? MAX_PROMPT_BYTES : 512);
                textOption(options, name, value);
                if ("model".equals(name)) model = part;
            }
        }
        if (imageCount == 0) throw Failure.invalid("image", "Expected a source image file.");
        return new Request(form, model, OpenAiImageGeneration.request(options), limit);
    }

    private static void textOption(ObjectNode options, String name, String value) {
        switch (name) {
            case "n" -> {
                if (!"1".equals(value)) throw Failure.invalid("n", "Image Editing supports one result image.");
                options.put(name, 1);
            }
            case "stream" -> {
                if (!"false".equals(value)) throw Failure.invalid("stream", "Image Editing supports buffered JSON.");
                options.put(name, false);
            }
            case "output_compression" -> {
                if (!COMPRESSION.matcher(value).matches())
                    throw Failure.invalid(name, "Expected an integer from 0 to 100 for JPEG or WebP.");
                options.put(name, Integer.parseInt(value));
            }
            case "input_fidelity" -> {
                if (!"high".equals(value) && !"low".equals(value)) throw Failure.invalid(name, "Expected high or low.");
            }
            default -> options.put(name, value);
        }
    }

    private static void validateFile(LlmMultipartForm form, LlmMultipartForm.Part part, boolean mask) {
        if (part.size() > MAX_FILE_BYTES) throw Failure.tooLarge();
        String field = mask ? "mask" : "image";
        var format =
                switch (part.contentType()) {
                    case "image/png" -> OpenAiImageGeneration.Format.PNG;
                    case "image/jpeg" -> OpenAiImageGeneration.Format.JPEG;
                    case "image/webp" -> OpenAiImageGeneration.Format.WEBP;
                    case null, default -> null;
                };
        if (part.filename() == null
                || format == null
                || mask && format != OpenAiImageGeneration.Format.PNG
                || !format.matchesPrefix(form.prefix(part, 12))) {
            throw Failure.invalid(
                    field, mask ? "Expected a PNG mask file." : "Expected a PNG, JPEG or WebP image file.");
        }
    }
}
