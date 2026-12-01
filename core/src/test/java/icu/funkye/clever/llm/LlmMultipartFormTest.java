package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmMultipartFormTest {
    private static final String BOUNDARY = "form 'safe' 123";
    private static final String CONTENT_TYPE = "Multipart/Form-Data; boundary=\"" + BOUNDARY + "\"";
    private static final String OPEN = "--" + BOUNDARY + "\r\n";
    private static final String CLOSE = "--" + BOUNDARY + "--\r\n";

    @Test
    void preservesRepeatedFilePartsAndBinaryBoundaryPrefixesWhenRewritingOnlyModel() {
        String body = text("model", "public")
                + file("image[]", "first.png", "image/png", "payload\r\n--" + BOUNDARY + "--not-a-delimiter")
                + file("image[]", "second.jpg", "IMAGE/JPEG", "second")
                + file("mask", "mask.png", "image/png", "mask")
                + CLOSE;
        var form = LlmMultipartForm.parse(bytes(body), List.of(CONTENT_TYPE), 4096);
        assertThat(form.contentType()).isEqualTo(CONTENT_TYPE);
        assertThat(form.entityType().getParameter("boundary")).isEqualTo(BOUNDARY);
        assertThat(form.parts())
                .extracting(LlmMultipartForm.Part::name)
                .containsExactly("model", "image[]", "image[]", "mask");
        assertThat(form.parts())
                .extracting(LlmMultipartForm.Part::filename)
                .containsExactly(null, "first.png", "second.jpg", "mask.png");
        assertThat(form.parts())
                .extracting(LlmMultipartForm.Part::contentType)
                .containsExactly(null, "image/png", "image/jpeg", "image/png");

        var model = form.parts().getFirst();
        assertThat(form.text(model, 128)).isEqualTo("public");
        assertThat(form.replaceText(model, "my/provider", 4096))
                .isEqualTo(bytes(body.replace("\r\npublic\r\n", "\r\nmy/provider\r\n")));
        assertThatThrownBy(() -> form.replaceText(model, "bad\r\n" + OPEN, 4096))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
        assertThatThrownBy(() -> form.replaceText(model, "longer", bytes(body).length - 1))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(413));
    }

    @Test
    void rejectsAmbiguousMimesAndMalformedOrUnboundedMultipart() {
        byte[] valid = bytes(text("model", "public") + CLOSE);
        for (List<String> types : List.of(
                List.<String>of(),
                List.of(CONTENT_TYPE, CONTENT_TYPE),
                List.of("multipart/form-data"),
                List.of(CONTENT_TYPE + "; BOUNDARY=other"),
                List.of("multipart/form-data, multipart/form-data"),
                List.of("multipart/form-data; boundary=" + "a".repeat(71)),
                List.of("multipart/form-data; boundary=\"end-space \""))) {
            rejects(valid, types, 4096, 415);
        }
        rejects(valid, List.of(CONTENT_TYPE), valid.length - 1, 413);
        for (String ambiguous : List.of(
                text("model", "m"),
                text("model", "m") + CLOSE + "unexpected epilogue",
                text("model", "m").replace("\r\n", "\n") + CLOSE,
                (text("model", "m") + CLOSE).replace("name=\"model\"", "name=\"model\"; NAME=\"other\""),
                (text("model", "m") + CLOSE).replace("name=\"model\"", "name=\"\r\nmodel\""),
                (text("model", "m") + CLOSE)
                        .replace("\r\n\r\n", "\r\nContent-Type: text/plain; charset=ISO-8859-1\r\n\r\n"),
                (text("model", "m") + CLOSE)
                        .replace("\r\n\r\n", "\r\nContent-Type: text/plain\r\ncontent-type: text/plain\r\n\r\n"),
                text("model", "m").repeat(33) + CLOSE,
                text("model", "m").replace("model", "m".repeat(5000)) + CLOSE)) {
            rejects(bytes(ambiguous), List.of(CONTENT_TYPE), 65_536, 400);
        }
    }

    private static void rejects(byte[] body, List<String> types, int maxBytes, int status) {
        assertThatThrownBy(() -> LlmMultipartForm.parse(body, types, maxBytes))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(status));
    }

    private static String text(String name, String value) {
        return OPEN + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private static String file(String name, String filename, String contentType, String value) {
        return OPEN + "content-disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n" + value + "\r\n";
    }

    private static byte[] bytes(String raw) {
        return raw.getBytes(StandardCharsets.UTF_8);
    }
}
