package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiFineTuningJobsTest {
    private static final String PUBLIC_FILE = "file-" + "a".repeat(32);
    private static final String PUBLIC_RESULT = "file-" + "c".repeat(32);
    private static final String JOB = "ftjob-" + "b".repeat(32);

    @Test
    void createsSupervisedJobsWithTypedBoundedOptionsAndPublicFiles() {
        var request = JSON.createObjectNode()
                .put("model", "training")
                .put("training_file", PUBLIC_FILE)
                .put("seed", 17)
                .put("suffix", "math")
                .putNull("validation_file");
        request.putObject("method")
                .put("type", "supervised")
                .putObject("supervised")
                .putObject("hyperparameters")
                .put("learning_rate_multiplier", 0.1)
                .put("n_epochs", 2)
                .put("batch_size", "auto");
        request.putObject("metadata").put("suite", "test");
        var parsed = OpenAiFineTuningJobs.create(request);
        assertThat(parsed.has("validation_file")).isFalse();
        assertThat(request.has("validation_file")).isTrue();
        assertThat(parsed.path("method")
                        .path("supervised")
                        .path("hyperparameters")
                        .path("n_epochs")
                        .intValue())
                .isEqualTo(2);
        for (var bad : List.of(
                request.deepCopy().put("training_file", "raw"),
                request.deepCopy().put("validation_file", PUBLIC_FILE),
                request.deepCopy().put("seed", -1),
                request.deepCopy().put("seed", "12"),
                request.deepCopy().put("suffix", "a".repeat(65)),
                request.deepCopy().put("metadata", 1),
                request.deepCopy().put("integrations", "remote"),
                request.deepCopy().put("hyperparameters", 2),
                request.deepCopy().set("method", JSON.createObjectNode().put("type", "reinforcement")),
                request.deepCopy()
                        .set(
                                "method",
                                JSON.createObjectNode()
                                        .put("type", "supervised")
                                        .put("supervised", 5)))) {
            assertThatThrownBy(() -> OpenAiFineTuningJobs.create(bad)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void validatesBothTextDatasetsWithoutExternalReferences() {
        var good =
                "{\"messages\":[{\"role\":\"user\",\"content\":\"問題\"},{\"role\":\"assistant\",\"content\":\"回答\",\"weight\":1}]}";
        OpenAiFineTuningJobs.validateInput((good + "\r\n" + good + "\n").getBytes(StandardCharsets.UTF_8));
        for (String bad : List.of(
                good.replace("\"問題\"", "[{}]"),
                good.replace("assistant", "tool"),
                good.replace("1}", "2}"),
                good.replace("\"messages\":", "\"messages\":null,\"messages\":"),
                good.replace("\"messages\":", "\"file_id\":\"external\",\"messages\":"),
                good + " null",
                "{\"messages\":[]}")) {
            assertThatThrownBy(() -> OpenAiFineTuningJobs.validateInput(bad.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThatThrownBy(() -> OpenAiFineTuningJobs.validateInput(new byte[OpenAiFineTuningJobs.MAX_INPUT_BYTES + 1]))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void projectsJobOwnershipBilledTokensAndProviderResultFiles() {
        var paused = job().putNull("seed").put("status", "paused");
        paused.putObject("method")
                .put("type", "supervised")
                .putObject("supervised")
                .putObject("hyperparameters")
                .put("n_epochs", 2);
        var observed = project(paused, new AtomicInteger());
        assertThat(observed.path("seed").isNull()).isTrue();
        assertThat(observed.path("method").path("supervised").path("hyperparameters"))
                .isEqualTo(observed.path("hyperparameters"));
        assertThat(OpenAiFineTuningJobs.terminal("paused")).isFalse();
        var reply = job();
        reply.put("status", "succeeded")
                .put("trained_tokens", 100)
                .put("finished_at", 5)
                .put("fine_tuned_model", "ft:private:model")
                .put("organization_id", "private-organization");
        reply.withArray("result_files").add("file-result");
        var count = new AtomicInteger();
        var result = project(reply, count);
        assertThat(count.get()).isEqualTo(1);
        assertThat(result.path("id").textValue()).isEqualTo(JOB);
        assertThat(result.path("trained_tokens").longValue()).isEqualTo(100);
        assertThat(result.path("model").textValue()).isEqualTo("training");
        assertThat(result.path("fine_tuned_model").textValue()).isEqualTo("ft:" + JOB);
        assertThat(result.path("result_files").get(0).textValue()).isEqualTo(PUBLIC_RESULT);
        assertThat(result.toString()).doesNotContain("private", "file-result", "ftjob-native");
        assertThat(OpenAiFineTuningJobs.terminal("succeeded")).isTrue();
        assertThat(OpenAiFineTuningJobs.terminal("running")).isFalse();
        for (var bad : List.of(
                reply.deepCopy().put("model", "other"),
                reply.deepCopy().put("training_file", 12),
                reply.deepCopy().put("validation_file", 7),
                reply.deepCopy().put("validation_file", "another-native-file"),
                reply.deepCopy().put("status", 2),
                reply.deepCopy().put("trained_tokens", -1),
                reply.deepCopy().put("trained_tokens", 1.5),
                reply.deepCopy().put("fine_tuned_model", "x\n"),
                reply.deepCopy().put("finished_at", 1),
                reply.deepCopy()
                        .set(
                                "result_files",
                                JSON.createArrayNode().add("file-result").add("file-result")),
                reply.deepCopy()
                        .set(
                                "result_files",
                                JSON.createArrayNode().add("file-result").add("file-private-training")))) {
            assertThatThrownBy(() -> project(bad, count)).isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThat(count.get()).isEqualTo(1);
        var failed = job().put("status", "failed");
        failed.putObject("error")
                .put("param", "training_file")
                .put("message", "private user data")
                .put("code", "private code");
        assertThat(project(failed, count).path("error").toString())
                .contains("training_file", "fine_tuning_failed")
                .doesNotContain("private");
    }

    @Test
    void eventCursorsBelongToOneJobAndMessagesAndMetricsRemainBounded() {
        var bindings = new HashMap<String, String>();
        var page = JSON.createObjectNode().put("object", "list").put("has_more", true);
        var rows = page.putArray("data");
        rows.addObject()
                .put("id", "ft-event-native1")
                .put("object", "fine_tuning.job.event")
                .put("created_at", 5)
                .put("level", "warn")
                .put("message", "Model ft:native for private tenant");
        var metrics = rows.addObject()
                .put("id", "ft-event-native2")
                .put("object", "fine_tuning.job.event")
                .put("created_at", 5)
                .put("level", "info")
                .put("message", "private")
                .put("type", "metrics");
        metrics.putObject("data").put("train_loss", 0.5).put("private", 27).put("step", "sensitive");
        var publicPage = OpenAiFineTuningJobs.events(page, JOB, bindings);
        assertThat(publicPage.toString())
                .doesNotContain("native", "private", "sensitive")
                .contains("Training metrics", "train_loss");
        String cursor = publicPage.path("data").get(1).path("id").textValue();
        assertThat(cursor).matches("ftevent-[0-9a-f]{64}");
        assertThat(bindings).containsEntry(cursor, "ft-event-native2").hasSize(2);
        var otherBindings = new HashMap<String, String>();
        assertThat(OpenAiFineTuningJobs.events(page, JOB, otherBindings)).isEqualTo(publicPage);
        assertThat(otherBindings).isEqualTo(bindings);
        otherBindings.clear();
        OpenAiFineTuningJobs.events(page, JOB + "x", otherBindings);
        assertThat(otherBindings.keySet()).doesNotContainAnyElementsOf(bindings.keySet());
        bindings.clear();
        rows.add(metrics.deepCopy());
        assertThatThrownBy(() -> OpenAiFineTuningJobs.events(page, JOB, bindings))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(bindings).isEmpty();
        rows.removeAll();
        assertThatThrownBy(() -> OpenAiFineTuningJobs.events(page, JOB, bindings))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode job() {
        var job = JSON.createObjectNode()
                .put("id", "ftjob-native")
                .put("object", "fine_tuning.job")
                .put("status", "queued")
                .put("created_at", 2)
                .put("seed", 5)
                .put("training_file", "file-private-training")
                .put("model", "private-base");
        job.putArray("result_files");
        return job;
    }

    private static ObjectNode project(ObjectNode reply, AtomicInteger count) {
        return OpenAiFineTuningJobs.project(
                reply,
                JOB,
                "training",
                "private-base",
                Map.of("training_file", "file-private-training"),
                Map.of("training_file", PUBLIC_FILE),
                ignored -> {
                    count.incrementAndGet();
                    return PUBLIC_RESULT;
                });
    }
}
