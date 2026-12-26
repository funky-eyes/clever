package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiVideoJobsTest {
    private static final String ID = "video_0123456789abcdef0123456789abcdef";
    private static final String MODEL = "cogvideox-3";

    @Test
    void submissionUsesOnlyTheConfiguredModelAndNarrowTextInputs() {
        var request = OpenAiVideoWire.zhipu(
                OpenAiVideoWire.submit(request("{\"model\":\"video\",\"prompt\":\"梅花\",\"seconds\":10}"), 1024));
        assertThat(request.alias()).isEqualTo("video");
        assertThat(request.upstream(MODEL, OpenAiVideoWire.requestId(ID)))
                .isEqualTo(
                        JSON.readTree(
                                """
                {"model":"cogvideox-3","prompt":"梅花","duration":10,"size":"1280x720",
                "request_id":"0123456789abcdef0123456789abcdef"}
                """));
        for (var invalid : List.of(
                "{\"model\":\"video\",\"prompt\":\"\",\"seconds\":10}",
                "{\"model\":\"video\",\"prompt\":\"text\",\"seconds\":10.0}",
                "{\"model\":\"video\",\"prompt\":\"text\",\"seconds\":8}",
                "{\"model\":\"video\",\"prompt\":\"text\",\"size\":\"9999x9999\"}",
                "{\"model\":\"video\",\"prompt\":\"text\",\"image_url\":\"https://example.net/file\"}",
                "{\"model\":\"video\",\"model\":\"other\",\"prompt\":\"text\"}")) {
            assertThatThrownBy(() -> OpenAiVideoWire.zhipu(OpenAiVideoWire.submit(request(invalid), 1024)))
                    .isInstanceOfSatisfying(
                            Failure.class, error -> assertThat(error.status).isEqualTo(400));
        }
    }

    @Test
    void acceptsSdkMultipartFieldsAndRejectsDuplicateOrFileParts() {
        String modelPart = formPart("model", "video");
        String promptPart = formPart("prompt", "绘制花朵");
        String secondsPart = formPart("seconds", "5");
        var request =
                OpenAiVideoWire.zhipu(OpenAiVideoWire.submit(multipart(modelPart + promptPart + secondsPart), 4096));
        assertThat(request).isEqualTo(new OpenAiVideoWire.Submit("video", "绘制花朵", 5, "1280x720"));

        for (String body : List.of(
                modelPart + modelPart + promptPart,
                modelPart + promptPart + formPart("input_reference", "remote-file"),
                modelPart + "--sdk-boundary\r\nContent-Disposition: form-data; name=\"prompt\"; filename=\"prompt.txt\""
                        + "\r\nContent-Type: text/plain\r\n\r\ntext\r\n")) {
            assertThatThrownBy(() -> OpenAiVideoWire.submit(multipart(body), 4096))
                    .isInstanceOfSatisfying(
                            Failure.class, error -> assertThat(error.status).isEqualTo(400));
        }
        assertThatThrownBy(() -> OpenAiVideoWire.submit(multipart(modelPart + promptPart), 10))
                .isInstanceOfSatisfying(
                        Failure.class, error -> assertThat(error.status).isEqualTo(413));
    }

    @Test
    void rejectsAmbiguousRenditionsAndInvalidDeploymentOrigins() {
        var invalidRendition = new GatewayRequest(
                "GET", "/v1/videos/" + ID + "/content", "variant=video&variant=video", Map.of(), new byte[0], null);
        assertThatThrownBy(() -> OpenAiVideoWire.validateQuery(invalidRendition, true))
                .isInstanceOf(Failure.class);
        for (var origin : List.of(
                "https://example.test/private-path",
                "http://example.test",
                "*.example.test",
                "https://example.test?credential=private",
                "https://example.test:99999",
                "https://example.test/[x]")) {
            assertThatThrownBy(() -> OpenAiVideoWire.assetOrigins(origin))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(origin);
        }
    }

    private static String formPart(String name, String value) {
        return "--sdk-boundary\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private static GatewayRequest multipart(String body) {
        return new GatewayRequest(
                "POST",
                "/v1/videos",
                null,
                Map.of("content-type", List.of("multipart/form-data; boundary=sdk-boundary")),
                (body + "--sdk-boundary--\r\n").getBytes(StandardCharsets.UTF_8),
                null);
    }

    @Test
    void projectsOnlyAnObservationCorrelatedToThePinnedProviderJob() {
        var input = new OpenAiVideoWire.Submit("public-model", "private prompt", 5, "1280x720");
        var prior = OpenAiVideoWire.initial(input, ID, 100, 200);
        var remote = JSON.createObjectNode()
                .put("model", MODEL)
                .put("id", "remote")
                .put("request_id", OpenAiVideoWire.requestId(ID))
                .put("task_status", "PROCESSING");
        assertThat(OpenAiVideoWire.project(remote, prior, MODEL, "remote")
                        .path("status")
                        .textValue())
                .isEqualTo("in_progress");
        remote.put("task_status", "SUCCESS");
        remote.putArray("video_result").addObject().put("url", "provider-result");
        var completed = OpenAiVideoWire.project(remote, prior, MODEL, "remote");
        assertThat(completed.path("status").textValue()).isEqualTo("completed");
        assertThat(completed.path("progress").intValue()).isEqualTo(100);
        assertThat(completed.toString()).doesNotContain("private prompt", "provider-result", "remote", MODEL);
        for (var invalid : List.of(
                remote.deepCopy().put("id", "other"),
                remote.deepCopy().put("request_id", "other"),
                remote.deepCopy().put("model", "other"),
                remote.deepCopy().put("task_status", "UNKNOWN"))) {
            assertThatThrownBy(() -> OpenAiVideoWire.project(invalid, prior, MODEL, "remote"))
                    .isInstanceOfSatisfying(
                            Failure.class, error -> assertThat(error.status).isEqualTo(502));
        }
    }

    @Test
    void requiresAnIndependentExactOriginBeforeDisclosingASignedUrl() {
        var approved = OpenAiVideoWire.redirectOrigins("https://ASSET.example:443/,https://extra.example:9443");
        var storage = OpenAiVideoWire.assetOrigins("https://asset.example,https://asset.example:8443");
        var signed = OpenAiVideoWire.assetUri("https://asset.example/a.mp4?sig=q%2Babc%3D", storage);
        assertThat(OpenAiVideoWire.redirectLocation(signed, approved, "fixture-key"))
                .isEqualTo(signed.toString());
        assertThat(OpenAiVideoWire.redirectLocation(signed, OpenAiVideoWire.redirectOrigins(null), "fixture-key"))
                .isNull();
        assertThat(OpenAiVideoWire.redirectLocation(
                        URI.create("https://asset.example:8443/a.mp4"), approved, "fixture-key"))
                .isNull();
        assertThat(OpenAiVideoWire.redirectLocation(
                        URI.create("https://extra.example:9443/a.mp4"), approved, "fixture-key"))
                .isEqualTo("https://extra.example:9443/a.mp4");
        assertThatThrownBy(() -> OpenAiVideoWire.assetUri("https://extra.example:9443/a.mp4", storage))
                .isInstanceOf(Failure.class);
        for (String bad : List.of(
                "http://asset.example",
                "https://asset.example?sig=private",
                "https://private@asset.example",
                "https://asset.example#private",
                "https://asset.example//",
                "https://asset.example,",
                "https://asset.example/[x]")) {
            assertThatThrownBy(() -> OpenAiVideoWire.redirectOrigins(bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("CLEVER_LLM_VIDEO_REDIRECT_ORIGINS")
                    .hasMessageNotContaining("private");
        }
        for (String bad :
                List.of("fixture-key.mp4", "a.mp4?token=fixture%2Dkey", "a.mp4?v=%00", "a.mp4?v=" + "云".repeat(500))) {
            var asset = OpenAiVideoWire.assetUri("https://asset.example/" + bad, storage);
            assertThatThrownBy(() -> OpenAiVideoWire.redirectLocation(asset, approved, "fixture-key"))
                    .isInstanceOf(Failure.class)
                    .hasMessageNotContaining("fixture-key");
        }
    }

    @Test
    void assetDeliveryRestrictsOriginsAndChecksWireBoundsWithoutNeedingADeclaredLength() {
        var configured = OpenAiVideoWire.assetOrigins("https://extra.example:8443");
        var remote = JSON.createObjectNode();
        var file = remote.putArray("video_result").addObject();
        String valid = "https://sfile.chatglm.cn/testpath/video/abc.mp4?sig=private";
        assertThat(OpenAiVideoWire.asset(remoteWith(file, remote, valid), configured))
                .isEqualTo(URI.create(valid));
        assertThat(OpenAiVideoWire.asset(remoteWith(file, remote, "https://extra.example:8443/asset.mp4"), configured)
                        .getPort())
                .isEqualTo(8443);
        for (String invalid : List.of(
                "http://sfile.chatglm.cn/a.mp4",
                "https://sfile.chatglm.cn.evil/a.mp4",
                "https://user@sfile.chatglm.cn/a.mp4",
                "https://sfile.chatglm.cn:8443/a.mp4",
                "https://extra.example/a.mp4",
                "https://extra.example:8443/a/../b.mp4",
                "https://sfile.chatglm.cn/a%2Fb.mp4",
                "https://sfile.chatglm.cn/api",
                "https://sfile.chatglm.cn/a.mp4#x")) {
            assertThatThrownBy(() -> OpenAiVideoWire.asset(remoteWith(file, remote, invalid), configured))
                    .isInstanceOf(Failure.class);
        }
        assertThat(OpenAiVideoWire.contentLength(headers(Map.of("content-type", List.of("video/mp4"))), 10))
                .isEqualTo(-1);
        assertThat(OpenAiVideoWire.contentLength(
                        headers(Map.of("content-type", List.of("video/mp4"), "content-length", List.of("10"))), 10))
                .isEqualTo(10);
        for (var invalid : List.of(
                Map.of("content-type", List.of("video/mp4"), "content-length", List.of("11")),
                Map.of("content-type", List.of("video/mp4"), "content-length", List.of("1", "1")),
                Map.of("content-type", List.of("video/mp4", "video/mp4")),
                Map.of("content-type", List.of("video/mp4"), "content-encoding", List.of("gzip")),
                Map.of("content-type", List.of("application/octet-stream")))) {
            assertThatThrownBy(() -> OpenAiVideoWire.contentLength(headers(invalid), 10))
                    .isInstanceOf(Failure.class);
        }
    }

    private static tools.jackson.databind.node.ObjectNode remoteWith(
            tools.jackson.databind.node.ObjectNode file, tools.jackson.databind.node.ObjectNode remote, String url) {
        file.put("url", url);
        return remote;
    }

    private static HttpHeaders headers(Map<String, List<String>> values) {
        return HttpHeaders.of(values, (name, value) -> true);
    }

    private static GatewayRequest request(String json) {
        return new GatewayRequest(
                "POST",
                "/v1/videos",
                null,
                Map.of("Content-Type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8),
                null);
    }
}
