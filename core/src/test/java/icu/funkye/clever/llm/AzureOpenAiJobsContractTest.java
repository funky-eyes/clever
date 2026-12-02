package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.DEPLOYMENT;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.ENTRA;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.MULTIPART;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.bytes;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.file;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.form;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.json;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.reply;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.text;
import static org.assertj.core.api.Assertions.assertThat;

class AzureOpenAiJobsContractTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String NATIVE_BATCH_INPUT = "file-azure-input";
    private static final String NATIVE_BATCH_OUTPUT = "file-azure-output";
    private static final String NATIVE_TRAINING_FILE = "file-azure-training";
    private static final String NATIVE_BATCH = "batch_azure";
    private static final String NATIVE_FINE_TUNE = "ft-azure";
    private static final String FIRST_EVENT = "event-azure-first";
    private static final String SECOND_EVENT = "event-azure-second";
    private static final String BATCH_CONTENT =
            """
            {"custom_id":"request-1","method":"POST","url":"/v1/chat/completions","body":{"model":"%s","messages":[{"role":"user","content":"你好"}]}}
            """
                    .formatted(DEPLOYMENT);
    private static final String TRAINING_CONTENT =
            """
            {"messages":[{"role":"user","content":"你好"},{"role":"assistant","content":"您好"}]}
            """;
    private static final String OUTPUT_CONTENT = "{\"custom_id\":\"request-1\"}\n";

    @Test
    void runsOwnedBatchAndFineTuningJobsOnDatedAndV1AzureResources() throws Exception {
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture()) {
            for (String version : List.of("", "v1")) {
                boolean v1 = "v1".equals(version);
                fixture.onResource.set((exchange, path, body) -> azureReply(exchange, path, body, v1));
                var provider = fixture.provider(version, v1 ? ENTRA : "fixture-key");
                String files = fixture.alias(provider, LlmRegistry.Capability.FILES);
                String batch = fixture.alias(provider, LlmRegistry.Capability.BATCH);
                String tuning = fixture.alias(provider, LlmRegistry.Capability.FINE_TUNING);
                String caller = fixture.caller(files, batch, tuning);
                exerciseBatch(fixture, caller, version, v1);
                String fineTunePath = exerciseFineTuning(fixture, caller, tuning, version, v1);

                if (v1) {
                    fixture.onExchange.set(() -> fixture.registry.updateProvider(provider, true, "rotated-fixture"));
                    json(fixture.gateway.post(fineTunePath + "/cancel", caller, "{}"), 403);
                    assertThat(fixture.observed).isEmpty();
                    assertThat(json(fixture.gateway.get(fineTunePath, caller), 409)
                                    .path("error")
                                    .path("code")
                                    .asText())
                            .isEqualTo("job_provider_changed");
                } else {
                    var cancelled = json(fixture.gateway.post(fineTunePath + "/cancel", caller, "{}"), 200);
                    assertThat(cancelled.path("status").asText()).isEqualTo("cancelled");
                    fixture.resourceWire("POST", "fine_tuning/jobs/" + NATIVE_FINE_TUNE + "/cancel", version, false);
                    assertThat(json(fixture.gateway.get(fineTunePath, caller), 200))
                            .isEqualTo(cancelled);
                }
                assertThat(fixture.observed).isEmpty();
            }
        }
    }

    private static void exerciseBatch(
            AzureOpenAiMediaContractTest.Fixture fixture, String caller, String version, boolean v1) throws Exception {
        String fileId = upload(fixture, caller, version, v1, "batch", "batch.jsonl", BATCH_CONTENT);
        String request =
                """
                {"input_file_id":"%s","endpoint":"%s","completion_window":"24h"}
                """
                        .formatted(fileId, CHAT);
        json(fixture.gateway.post("/v1/batches", caller, request.replace(CHAT, "/v1/embeddings")), 400);
        assertThat(fixture.observed).isEmpty();

        var created = json(fixture.gateway.post("/v1/batches", caller, request), 200);
        assertThat(created.path("input_file_id").asText()).isEqualTo(fileId);
        assertThat(created.path("endpoint").asText()).isEqualTo(CHAT);
        String id = created.path("id").asText();
        assertThat(id).startsWith("batch_").isNotEqualTo(NATIVE_BATCH);
        fixture.resourceWire("GET", "files/" + NATIVE_BATCH_INPUT + "/content", version, v1);
        var outbound = OpenAiChatJson.requestObject(
                fixture.resourceWire("POST", "batches", version, v1).body());
        assertThat(outbound.path("input_file_id").asText()).isEqualTo(NATIVE_BATCH_INPUT);
        assertThat(outbound.path("endpoint").asText()).isEqualTo(v1 ? CHAT : "/chat/completions");

        var list = json(fixture.gateway.get("/v1/batches", caller), 200);
        assertThat(list.path("data").path(0).path("id").asText()).isEqualTo(id);
        assertThat(fixture.observed).isEmpty();
        var finished = json(fixture.gateway.get("/v1/batches/" + id, caller), 200);
        assertThat(finished.path("status").asText()).isEqualTo("completed");
        assertThat(finished.path("usage").path("total_tokens").intValue()).isEqualTo(9);
        String outputId = finished.path("output_file_id").asText();
        assertThat(OpenAiFilesWire.publicId(outputId)).isTrue();
        assertThat(outputId).isNotEqualTo(NATIVE_BATCH_OUTPUT);
        fixture.resourceWire("GET", "batches/" + NATIVE_BATCH, version, v1);
        fixture.resourceWire("GET", "files/" + NATIVE_BATCH_OUTPUT, version, v1);
        assertThat(fixture.gateway
                        .get("/v1/files/" + outputId + "/content", caller)
                        .body())
                .isEqualTo(OUTPUT_CONTENT);
        fixture.resourceWire("GET", "files/" + NATIVE_BATCH_OUTPUT + "/content", version, v1);
    }

    private static String exerciseFineTuning(
            AzureOpenAiMediaContractTest.Fixture fixture, String caller, String tuning, String version, boolean v1)
            throws Exception {
        String training = upload(fixture, caller, version, v1, "fine-tune", "training.jsonl", TRAINING_CONTENT);
        String request =
                """
                {"model":"%s","training_file":"%s","metadata":{"pipeline":"local"},"method":{
                 "type":"supervised","supervised":{"hyperparameters":{"n_epochs":2,"batch_size":"auto"}}}}
                """
                        .formatted(tuning, training);
        var created = json(fixture.gateway.post("/v1/fine_tuning/jobs", caller, request), 200);
        assertThat(created.path("training_file").asText()).isEqualTo(training);
        assertThat(created.path("model").asText()).isEqualTo(tuning);
        assertThat(created.path("status").asText()).isEqualTo("queued");
        assertThat(created.path("metadata").path("pipeline").asText()).isEqualTo("local");
        assertThat(created.path("result_files").isEmpty()).isTrue();
        String id = created.path("id").asText();
        assertThat(id).startsWith("ftjob-").isNotEqualTo(NATIVE_FINE_TUNE);
        fixture.resourceWire("GET", "files/" + NATIVE_TRAINING_FILE + "/content", version, v1);
        var sent = fixture.resourceWire("POST", "fine_tuning/jobs", version, v1);
        var outbound = OpenAiChatJson.requestObject(sent.body());
        assertThat(outbound.path("training_file").asText()).isEqualTo(NATIVE_TRAINING_FILE);
        assertThat(outbound.path("model").asText()).isEqualTo(DEPLOYMENT);
        if (v1) {
            assertThat(outbound.path("method").path("type").asText()).isEqualTo("supervised");
            assertThat(outbound.path("metadata").path("pipeline").asText()).isEqualTo("local");
        } else {
            assertThat(outbound.has("method")).isFalse();
            assertThat(outbound.has("metadata")).isFalse();
            assertThat(outbound.path("hyperparameters").path("n_epochs").intValue())
                    .isEqualTo(2);
            assertThat(outbound.path("hyperparameters").has("batch_size")).isFalse();
        }

        String path = "/v1/fine_tuning/jobs/" + id;
        var running = json(fixture.gateway.get(path, caller), 200);
        assertThat(running.path("status").asText()).isEqualTo("running");
        fixture.resourceWire("GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE, version, v1);
        var events = json(fixture.gateway.get(path + "/events?limit=1", caller), 200);
        assertThat(events.path("has_more").booleanValue()).isTrue();
        String cursor = events.path("data").path(0).path("id").asText();
        assertThat(cursor).startsWith("ftevent-").isNotEqualTo(FIRST_EVENT);
        fixture.resourceWire("GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE + "/events?limit=1", version, v1);
        var next = json(fixture.gateway.get(path + "/events?limit=1&after=" + cursor, caller), 200);
        assertThat(next.path("has_more").booleanValue()).isFalse();
        assertThat(next.path("data").path(0).path("id").asText()).isNotEqualTo(SECOND_EVENT);
        fixture.resourceWire(
                "GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE + "/events?limit=1&after=" + FIRST_EVENT, version, v1);
        return path;
    }

    private static String upload(
            AzureOpenAiMediaContractTest.Fixture fixture,
            String caller,
            String version,
            boolean v1,
            String purpose,
            String filename,
            String data)
            throws Exception {
        var response = fixture.gateway.postBytes(
                "/v1/files",
                caller,
                MULTIPART,
                form(text("purpose", purpose), file("file", filename, "application/octet-stream", bytes(data))));
        assertThat(response.statusCode()).isEqualTo(200);
        fixture.resourceWire("POST", "files", version, v1);
        return OpenAiChatJson.object(response.body()).path("id").asText();
    }

    private static boolean azureReply(HttpExchange exchange, String path, byte[] body, boolean v1) throws IOException {
        if (path.endsWith("/files")) {
            String fields = new String(body, StandardCharsets.UTF_8);
            boolean batch = fields.contains("name=\"purpose\"\r\n\r\nbatch\r\n");
            fileMetadata(
                    exchange,
                    201,
                    batch ? NATIVE_BATCH_INPUT : NATIVE_TRAINING_FILE,
                    batch ? "batch.jsonl" : "training.jsonl",
                    batch ? "batch" : "fine-tune",
                    null);
        } else if (path.endsWith("/files/" + NATIVE_BATCH_INPUT + "/content")) {
            reply(exchange, 200, "application/octet-stream", bytes(BATCH_CONTENT));
        } else if (path.endsWith("/files/" + NATIVE_TRAINING_FILE + "/content")) {
            reply(exchange, 200, "application/octet-stream", bytes(TRAINING_CONTENT));
        } else if (path.endsWith("/files/" + NATIVE_BATCH_OUTPUT + "/content")) {
            reply(exchange, 200, "application/octet-stream", bytes(OUTPUT_CONTENT));
        } else if (path.endsWith("/files/" + NATIVE_BATCH_OUTPUT)) {
            fileMetadata(exchange, 200, NATIVE_BATCH_OUTPUT, "output.jsonl", "batch_output", OUTPUT_CONTENT);
        } else if (path.endsWith("/batches") || path.endsWith("/batches/" + NATIVE_BATCH)) {
            batchReply(exchange, "GET".equals(exchange.getRequestMethod()), v1);
        } else if (path.contains("/fine_tuning/jobs")) {
            fineTuningReply(exchange, path, v1);
        } else {
            return false;
        }
        return true;
    }

    private static void fileMetadata(
            HttpExchange exchange, int status, String id, String filename, String purpose, String content)
            throws IOException {
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("object", "file")
                .put("id", id)
                .put("filename", filename)
                .put("purpose", purpose)
                .put("created_at", 15)
                .put("status", content == null ? "pending" : "processed");
        if (content != null) result.put("bytes", bytes(content).length);
        reply(exchange, status, "application/json", bytes(result.toString()));
    }

    private static void batchReply(HttpExchange exchange, boolean completed, boolean v1) throws IOException {
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("object", "batch")
                .put("id", NATIVE_BATCH)
                .put("input_file_id", NATIVE_BATCH_INPUT)
                .put("endpoint", v1 ? CHAT : "/chat/completions")
                .put("completion_window", "24h")
                .put("created_at", 21)
                .put("status", completed ? "completed" : "validating");
        if (completed) {
            result.put("output_file_id", NATIVE_BATCH_OUTPUT);
            result.putObject("usage")
                    .put("input_tokens", 5)
                    .put("output_tokens", 4)
                    .put("total_tokens", 9);
        }
        reply(exchange, 200, "application/json", bytes(result.toString()));
    }

    private static void fineTuningReply(HttpExchange exchange, String path, boolean v1) throws IOException {
        if (path.endsWith("/events")) {
            boolean next = exchange.getRequestURI().getRawQuery().contains("after=");
            var result =
                    OpenAiChatJson.JSON.createObjectNode().put("object", "list").put("has_more", !next);
            result.putArray("data")
                    .addObject()
                    .put("object", "fine_tuning.job.event")
                    .put("id", next ? SECOND_EVENT : FIRST_EVENT)
                    .put("created_at", next ? 24 : 23)
                    .put("level", "info")
                    .put("message", "Training started.");
            reply(exchange, 200, "application/json", bytes(result.toString()));
            return;
        }
        boolean created = path.endsWith("/fine_tuning/jobs");
        String state = path.endsWith("/cancel") ? "cancelled" : "running";
        if (created) state = v1 ? "queued" : "pending";
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("object", "fine_tuning.job")
                .put("id", NATIVE_FINE_TUNE)
                .put("model", DEPLOYMENT)
                .put("training_file", NATIVE_TRAINING_FILE)
                .put("created_at", 22)
                .put("status", state);
        if (v1) result.putNull("seed").putArray("result_files");
        reply(exchange, created && !v1 ? 201 : 200, "application/json", bytes(result.toString()));
    }
}
