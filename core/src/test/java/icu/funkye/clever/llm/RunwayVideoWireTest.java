package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunwayVideoWireTest {
    private static final String NATIVE_ID = "d2e3d1f4-1b3c-4b5c-8d46-1c1d7ee86892";

    @Test
    void usesDocumentedGenAndVeoLimitsAndVersionedBearerOnBothCalls() {
        var input = new OpenAiVideoWire.Submit("video", "梅花", 4, "1920x1080");
        assertThatThrownBy(() -> RunwayVideoWire.normalize(input, "gen4.5"))
                .isInstanceOfSatisfying(
                        Failure.class, error -> assertThat(error.status).isEqualTo(400));
        assertThatThrownBy(() -> RunwayVideoWire.normalize(
                        new OpenAiVideoWire.Submit("video", "梅花", 5, "1280x720"), "veo3.1_fast"))
                .isInstanceOf(Failure.class);
        assertThatThrownBy(() -> RunwayVideoWire.normalize(
                        new OpenAiVideoWire.Submit("video", "🌸".repeat(501), null, null), "gen4.5"))
                .isInstanceOf(Failure.class);
        assertThat(LlmRegistry.supportsModel("runwayml", LlmRegistry.Capability.VIDEO, "gen4.5"))
                .isTrue();
        assertThat(LlmRegistry.supportsModel("runwayml", LlmRegistry.Capability.VIDEO, "cogvideox-3"))
                .isFalse();
        assertThat(LlmRegistry.supports("runwayml", LlmRegistry.Capability.CHAT))
                .isFalse();
        var normalized = RunwayVideoWire.normalize(input, "veo3.1");
        for (String base : List.of("https://api.dev.runwayml.com", "https://api.dev.runwayml.com/v1/")) {
            var submit = RunwayVideoWire.submit(URI.create(base), "fixture", "veo3.1", normalized);
            var poll = RunwayVideoWire.poll(URI.create(base), "fixture", NATIVE_ID);
            assertThat(submit.target().getRawPath()).isEqualTo("/v1/text_to_video");
            assertThat(poll.target().getRawPath()).isEqualTo("/v1/tasks/" + NATIVE_ID);
            assertThat(poll.method()).isEqualTo("GET");
            for (var outgoing : List.of(submit, poll)) {
                assertThat(outgoing.headers())
                        .containsEntry("Authorization", "Bearer fixture")
                        .containsEntry("X-Runway-Version", "2024-11-06");
            }
            assertThat(OpenAiChatJson.object(submit.body()))
                    .isEqualTo(
                            JSON.readTree(
                                    """
                    {"model":"veo3.1","promptText":"梅花","duration":4,"ratio":"1920:1080"}
                    """));
        }
    }

    @Test
    void onlyProjectsKnownStatesForTheSelectedTask() {
        var previous = JSON.createObjectNode().put("id", "public").put("model", "alias");
        var remote = JSON.createObjectNode().put("id", NATIVE_ID);
        assertThat(RunwayVideoWire.project(remote, previous, NATIVE_ID, true)
                        .path("status")
                        .stringValue(null))
                .isEqualTo("queued");
        for (String status : List.of("PENDING", "THROTTLED", "RUNNING", "FAILED", "CANCELLED", "SUCCEEDED")) {
            remote.put("status", status);
            remote.put("failure", "upstream private details");
            remote.putArray("output").add(signedUrl()).add("https://other.test/audio.wav");
            String projected =
                    switch (status) {
                        case "PENDING", "THROTTLED" -> "queued";
                        case "RUNNING" -> "in_progress";
                        case "SUCCEEDED" -> "completed";
                        default -> "failed";
                    };
            assertThat(RunwayVideoWire.project(remote, previous, NATIVE_ID, false)
                            .toString())
                    .contains(projected)
                    .doesNotContain(NATIVE_ID, "upstream private", "private-token");
        }
        assertInvalidPoll(remote.deepCopy().put("id", "some-other-task"), previous);
        assertInvalidPoll(remote.deepCopy().put("status", "UNKNOWN"), previous);
        var malformed = remote.deepCopy().put("status", "SUCCEEDED");
        malformed.putArray("output").addObject().put("url", signedUrl());
        assertInvalidPoll(malformed, previous);
    }

    @Test
    void acceptsOnlySignedAssetUrlsWithinTheHttpsOriginFence() {
        var origins = OpenAiVideoWire.assetOriginsWithDefaults(null, RunwayVideoWire.ASSET_HOST);
        var task = JSON.createObjectNode();
        task.putArray("output").add(signedUrl());
        assertThat(RunwayVideoWire.asset(task, origins).getRawQuery()).isEqualTo("_jwt=private-token");
        for (String url : List.of(
                signedUrl().replace("https:", "http:"),
                signedUrl().replace("dnznrvs05pmza.cloudfront.net", "other.cloudfront.net"),
                signedUrl().replace("output.mp4", "../output.mp4"),
                signedUrl().replace("output.mp4", "asset.json"),
                signedUrl() + "#ignored")) {
            task.putArray("output").add(url);
            assertThatThrownBy(() -> RunwayVideoWire.asset(task, origins))
                    .as(url)
                    .isInstanceOf(Failure.class);
        }
    }

    private static String signedUrl() {
        return "https://dnznrvs05pmza.cloudfront.net/output.mp4?_jwt=private-token";
    }

    private static void assertInvalidPoll(ObjectNode task, ObjectNode previous) {
        assertThatThrownBy(() -> RunwayVideoWire.project(task, previous, NATIVE_ID, false))
                .isInstanceOfSatisfying(
                        Failure.class, error -> assertThat(error.status).isEqualTo(502));
    }
}
