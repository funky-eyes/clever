package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiBatchJobsTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBEDDINGS = "/v1/embeddings";
    private static final String INPUT_PUBLIC = "file-00000000000000000000000000000001";
    private static final String OUTPUT_PUBLIC = "file-00000000000000000000000000000002";
    private static final String JOB_PUBLIC = "batch_00000000000000000000000000000003";
    private static final String ROW =
            """
            {"custom_id":"one","method":"POST","url":"/v1/chat/completions","body":{
            "messages":[{"role":"user","content":"中文，日本語"}],"model":"native"}}
            """
                    .replace("\n", "");

    @Test
    void createOnlyAcceptsPublicFilesAndSupportedEndpoints() {
        var body = object().put("input_file_id", INPUT_PUBLIC)
                .put("endpoint", CHAT)
                .put("completion_window", "24h");
        body.putObject("metadata").put("department", "quality");
        assertThat(OpenAiBatchJobs.create(body)).isEqualTo(body).isNotSameAs(body);
        for (var invalid : List.of(
                object(),
                body.deepCopy().put("input_file_id", 1),
                body.deepCopy().put("input_file_id", "file-native"),
                body.deepCopy().put("endpoint", "/v1/files"),
                body.deepCopy().put("completion_window", "1h"),
                body.deepCopy().put("secret", "hush"),
                body.deepCopy().put("metadata", false))) {
            assertThatThrownBy(() -> OpenAiBatchJobs.create(invalid))
                    .isInstanceOfSatisfying(
                            Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
        }
    }

    @Test
    void parsesEveryRowAtItsPhysicalBoundary() {
        OpenAiBatchJobs.validateInput(bytes(ROW + "\r\n" + ROW.replace("one", "two") + "\n"), CHAT, "native");
        for (String bad : List.of(
                "",
                " ",
                ROW + "\n\n",
                ROW + "\n" + ROW,
                ROW + "{}",
                ROW.replace("\"POST\"", "\"POST\",\"method\":\"POST\""),
                ROW.replace("\"native\"", "\"native\",\"model\":\"other\""),
                ROW.replace("\"one\"", "123"),
                ROW.replace("\"one\"", "\"\""),
                ROW.replace("POST", "DELETE"),
                ROW.replace("\"POST\"", "123"),
                ROW.replace(CHAT, "/v1/files"),
                ROW.replace("native", "other-model"),
                ROW.replace("\"中文，日本語\"", "{\"file_id\":\"file-other\"}"),
                ROW.replace("\"model\":", "\"tools\":[],\"model\":"),
                ROW.replace("\"model\":", "\"stream\":true,\"model\":"),
                ROW + "\n" + ROW.replace("one", "two").replace("native", "other-model"))) {
            assertThatThrownBy(() -> OpenAiBatchJobs.validateInput(bytes(bad), CHAT, "native"))
                    .isInstanceOfSatisfying(
                            Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
        }
        var invalidUtf8 = bytes(ROW);
        invalidUtf8[ROW.indexOf("中")] = (byte) 0xff;
        assertThatThrownBy(() -> OpenAiBatchJobs.validateInput(invalidUtf8, CHAT, "native"))
                .isInstanceOfSatisfying(
                        Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
    }

    @Test
    void enforcesAggregateInputSizeAndRowCount() {
        String lines = IntStream.range(0, OpenAiBatchJobs.MAX_ROWS)
                .mapToObj(i -> ROW.replace("one", "id-" + i))
                .collect(Collectors.joining("\n"));
        OpenAiBatchJobs.validateInput(bytes(lines), CHAT, "native");
        assertThatThrownBy(() -> OpenAiBatchJobs.validateInput(bytes(lines + "\n" + ROW), CHAT, "native"))
                .isInstanceOfSatisfying(
                        Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
        var size = Arrays.copyOf(bytes(ROW), OpenAiBatchJobs.MAX_INPUT_BYTES + 1);
        assertThatThrownBy(() -> OpenAiBatchJobs.validateInput(size, CHAT, "native"))
                .isInstanceOfSatisfying(
                        Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
    }

    @Test
    void embeddingsAcceptsOnlyTextInputs() {
        var row =
                """
                {"custom_id":"one","method":"POST","url":"/v1/embeddings","body":{
                "model":"native","input":["a","b"],"encoding_format":"float","dimensions":16}}
                """
                        .replace("\n", "");
        OpenAiBatchJobs.validateInput(bytes(row), EMBEDDINGS, "native");
        for (var bad : List.of(
                row.replace("\"a\",\"b\"", "42"),
                row.replace("\"a\"", "{\"file_id\":\"other\"}"),
                row.replace("\"dimensions\":16", "\"extra_headers\":{}"),
                row.replace("float", "raw"))) {
            assertThatThrownBy(() -> OpenAiBatchJobs.validateInput(bytes(bad), EMBEDDINGS, "native"))
                    .isInstanceOfSatisfying(
                            Failure.class, failure -> assertThat(failure.status).isEqualTo(400));
        }
    }

    @Test
    void projectsBoundFileAndUsageWithNoProviderPayload() {
        var upstream = upstream()
                .put("status", "completed")
                .put("completed_at", 200)
                .put("output_file_id", "file-result")
                .put("private_extra", "secret")
                .put("model", "native");
        upstream.putObject("errors").put("raw", "private stack");
        upstream.putObject("request_counts")
                .put("completed", 5)
                .put("failed", 1)
                .put("total", 6);
        var usage = upstream.putObject("usage")
                .put("input_tokens", 7)
                .put("output_tokens", 3)
                .put("total_tokens", 10);
        usage.putObject("input_tokens_details").put("cached_tokens", 1);
        usage.putObject("output_tokens_details").put("reasoning_tokens", 2);
        var result = project(upstream);
        assertThat(result.path("id").textValue()).isEqualTo(JOB_PUBLIC);
        assertThat(result.path("model").textValue()).isEqualTo("alias");
        assertThat(result.path("input_file_id").textValue()).isEqualTo(INPUT_PUBLIC);
        assertThat(result.path("output_file_id").textValue()).isEqualTo(OUTPUT_PUBLIC);
        assertThat(result.has("errors")).isFalse();
        assertThat(result.has("private_extra")).isFalse();
        assertThat(result.toString()).doesNotContain("file-result", "job-native", "file-native");
        assertThat(OpenAiBatchJobs.usage(result)).isEqualTo(new LlmUsageStore.Counts(7, 3, 1L, 10));
        assertThat(OpenAiBatchJobs.usage(project(upstream()))).isNull();
        for (String state : List.of("completed", "failed", "cancelled", "expired"))
            assertThat(OpenAiBatchJobs.terminal(state)).isTrue();
        for (String state : List.of("in_progress", "validating", "finalizing", "cancelling"))
            assertThat(OpenAiBatchJobs.terminal(state)).isFalse();
    }

    @Test
    void rejectsInvalidProviderDataBeforeRegisteringResultFile() {
        var unknownUsage = upstream();
        unknownUsage
                .putObject("usage")
                .put("input_tokens", 7)
                .put("output_tokens", 3)
                .put("total_tokens", 8);
        var badCounts = upstream();
        badCounts
                .putObject("request_counts")
                .put("completed", 3)
                .put("failed", 2)
                .put("total", 4);
        var excessive = upstream();
        excessive
                .putObject("request_counts")
                .put("completed", 0)
                .put("failed", 0)
                .put("total", 1001);
        var partialCompleted = upstream().put("status", "completed");
        partialCompleted
                .putObject("request_counts")
                .put("completed", 1)
                .put("failed", 2)
                .put("total", 4);
        var registered = new AtomicInteger();
        for (var bad : List.of(
                upstream().put("status", "succeeded"),
                upstream().put("created_at", "100"),
                upstream().put("input_file_id", "someone-else"),
                upstream().put("model", "wrong-model"),
                upstream().put("object", 123),
                upstream().put("model", false),
                upstream().put("endpoint", EMBEDDINGS),
                upstream().put("completion_window", "48h"),
                upstream().put("output_file_id", "../files/private"),
                upstream().put("output_file_id", "file-native"),
                upstream().put("output_file_id", "file-ok").put("error_file_id", "../oops"),
                upstream().put("output_file_id", "same-id").put("error_file_id", "same-id"),
                unknownUsage,
                badCounts,
                excessive,
                partialCompleted)) {
            assertThatThrownBy(() -> OpenAiBatchJobs.project(
                            bad, JOB_PUBLIC, "alias", "native", "file-native", INPUT_PUBLIC, CHAT, id -> {
                                registered.incrementAndGet();
                                return OUTPUT_PUBLIC;
                            }))
                    .isInstanceOfSatisfying(
                            Failure.class, failure -> assertThat(failure.status).isEqualTo(502));
        }
        assertThat(registered).hasValue(0);
    }

    private static ObjectNode project(ObjectNode upstream) {
        return OpenAiBatchJobs.project(
                upstream, JOB_PUBLIC, "alias", "native", "file-native", INPUT_PUBLIC, CHAT, id -> {
                    assertThat(id).isEqualTo("file-result");
                    return OUTPUT_PUBLIC;
                });
    }

    private static ObjectNode upstream() {
        return object().put("id", "job-native")
                .put("object", "batch")
                .put("input_file_id", "file-native")
                .put("endpoint", CHAT)
                .put("completion_window", "24h")
                .put("created_at", 100)
                .put("status", "validating");
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode object() {
        return OpenAiChatJson.JSON.createObjectNode();
    }
}
