package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import icu.funkye.clever.persistence.jdbc.JdbcLlmJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
    // Valid public ID syntax forces a lookup, even when the provider happens to use our shape.
    private static final String NATIVE_BATCH_INPUT = "file-" + "a".repeat(32);
    private static final String NATIVE_BATCH_OUTPUT = "file-" + "b".repeat(32);
    private static final String NATIVE_TRAINING_FILE = "file-" + "c".repeat(32);
    private static final String NATIVE_BATCH = "batch_" + "d".repeat(32);
    private static final String NATIVE_FINE_TUNE = "ftjob-" + "e".repeat(32);
    private static final String FIRST_EVENT = "ftevent-" + "f".repeat(64);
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

    private record RestrictedCallers(String filesOnly, String jobsOnly) {
        List<String> keys() {
            return List.of(filesOnly, jobsOnly);
        }
    }

    @Test
    void fineTuningMetadataCanBeDeniedWithoutCallingTheFileOrJobProvider() throws Exception {
        var rules = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"check","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"restricted"}]}}],
                 "bindings":[{"guardrail_id":"check","scope":"deployment","surface":"fine_tuning"}]}
                """);
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture(new LlmChatGuardrails(null, rules))) {
            fixture.onResource.set((exchange, path, body) -> azureReply(exchange, path, body, true));
            var provider = fixture.provider("v1", ENTRA);
            var files = fixture.alias(provider, LlmRegistry.Capability.FILES);
            var tuning = fixture.alias(provider, LlmRegistry.Capability.FINE_TUNING);
            var caller = fixture.caller(files, tuning);
            var training = upload(fixture, caller, "v1", true, "fine-tune", "training.jsonl", TRAINING_CONTENT);
            var request =
                    """
                    {"model":"%s","training_file":"%s","metadata":{"pipeline":"restricted"},"method":{"type":"supervised"}}
                    """
                            .formatted(tuning, training);
            assertThat(json(fixture.gateway.post("/v1/fine_tuning/jobs", caller, request), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.observed).isEmpty();
            json(fixture.gateway.post("/v1/fine_tuning/jobs", caller, request.replace("restricted", "local")), 200);
            assertThat(fixture.observed).hasSize(2);
        }
    }

    @Test
    void attachmentInspectsBatchCreationBeforeReadingTheFileAndLeavesFileBytesAlone() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"screen","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"restricted"},
                  {"direction":"input","action":"block","literal":"你好"}]}}],
                 "bindings":[{"guardrail_id":"screen","scope":"deployment","surface":"batches"}]}
                """);
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture(new LlmChatGuardrails(null, bindings))) {
            fixture.onResource.set((exchange, path, body) -> azureReply(exchange, path, body, true));
            var provider = fixture.provider("v1", ENTRA);
            var files = fixture.alias(provider, LlmRegistry.Capability.FILES);
            var batch = fixture.alias(provider, LlmRegistry.Capability.BATCH);
            var caller = fixture.caller(files, batch);
            var fileId = upload(fixture, caller, "v1", true, "batch", "batch.jsonl", BATCH_CONTENT);
            var body =
                    """
                    {"input_file_id":"%s","endpoint":"%s","completion_window":"24h","metadata":{"note":"restricted"}}
                    """
                            .formatted(fileId, CHAT);
            assertThat(fixture.observed).isEmpty();
            var blocked = json(fixture.gateway.post("/v1/batches", caller, body), 422);
            assertThat(blocked.at("/error/code").asText()).isEqualTo("guardrail_blocked");
            assertThat(blocked.toString()).doesNotContain("restricted");
            assertThat(fixture.observed).isEmpty();
            var accepted =
                    json(fixture.gateway.post("/v1/batches", caller, body.replace("restricted", "ordinary")), 200);
            assertThat(accepted.path("input_file_id").asText()).isEqualTo(fileId);
            assertThat(fixture.observed).hasSize(2);
        }
    }

    @Test
    @Timeout(25)
    void readingOutputUsageNeverBackfillsAnUnreportedBatchOrRepeatsItsSummary() throws Exception {
        String output =
                """
                {"custom_id":"request-1","response":{"status_code":200,"body":{"model":"%s","usage":{"prompt_tokens":9,"completion_tokens":3}}}}
                """
                        .formatted(DEPLOYMENT);
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture();
                var inference = new LlmCloudUsageCapture(fixture.transport, fixture.usage);
                var summaries = new LlmCloudUsageCapture(fixture.transport, fixture.usage, false, true)) {
            fixture.onResource.set((exchange, path, body) -> {
                if (path.endsWith("/batches/" + NATIVE_BATCH)) {
                    batchReply(exchange, true, true, false);
                } else if (path.endsWith("/files/" + NATIVE_BATCH_OUTPUT)) {
                    fileMetadata(exchange, 200, NATIVE_BATCH_OUTPUT, "output.jsonl", "batch_output", output);
                } else if (path.endsWith("/files/" + NATIVE_BATCH_OUTPUT + "/content")) {
                    reply(exchange, 200, "application/jsonl", bytes(output));
                } else return azureReply(exchange, path, body, true);
                return true;
            });
            var provider = fixture.provider("v1", ENTRA);
            String files = fixture.alias(provider, LlmRegistry.Capability.FILES);
            String batch = fixture.alias(provider, LlmRegistry.Capability.BATCH);
            String creator = fixture.caller(files, batch);
            String teammate = fixture.caller(files, batch);
            String filesOnly = fixture.caller(files);
            String input = upload(fixture, creator, "v1", true, "batch", "batch.jsonl", BATCH_CONTENT);
            String body =
                    """
                    {"input_file_id":"%s","endpoint":"%s","completion_window":"24h"}
                    """
                            .formatted(input, CHAT);
            var created = json(fixture.gateway.post("/v1/batches", creator, body), 200);
            fixture.resourceWire("GET", "files/" + NATIVE_BATCH_INPUT + "/content", "v1", true);
            fixture.resourceWire("POST", "batches", "v1", true);
            String id = created.path("id").asText();
            var jobs = new JdbcLlmJobStore(fixture.db);
            var initial = jobs.findBound(fixture.team, "batch", id).orElseThrow();
            assertThat(initial.callerId()).isNotBlank();
            assertThat(initial.snapshot().terminal()).isFalse();

            // A teammate first observes completion. Only the metadata is needed to bind the artifact.
            var completed = json(fixture.gateway.get("/v1/batches/" + id, teammate), 200);
            assertThat(completed.path("status").asText()).isEqualTo("completed");
            assertThat(completed.has("usage")).isFalse();
            fixture.resourceWire("GET", "batches/" + NATIVE_BATCH, "v1", true);
            fixture.resourceWire("GET", "files/" + NATIVE_BATCH_OUTPUT, "v1", true);
            assertThat(fixture.observed).isEmpty();
            String path = "/v1/files/" + completed.path("output_file_id").asText() + "/content";
            json(fixture.gateway.get(path, filesOnly), 404);
            assertThat(fixture.observed).isEmpty();

            for (String caller : List.of(teammate, creator)) {
                var content = fixture.gateway.get(path, caller);
                assertThat(content.statusCode()).isEqualTo(200);
                assertThat(content.body()).isEqualTo(output);
                fixture.resourceWire("GET", "files/" + NATIVE_BATCH_OUTPUT + "/content", "v1", true);
                assertThat(json(fixture.gateway.get("/v1/batches/" + id, caller), 200))
                        .isEqualTo(completed);
                assertThat(fixture.observed).isEmpty();
            }
            var stored = jobs.findBound(fixture.team, "batch", id).orElseThrow();
            assertThat(stored.callerId()).isEqualTo(initial.callerId());
            assertThat(stored.snapshot().terminal()).isTrue();
            assertThat(stored.snapshot().inputTokens()).isNull();
            assertThat(stored.snapshot().outputTokens()).isNull();
            assertThat(stored.snapshot().json()).doesNotContain("request-1", "prompt_tokens", "completion_tokens");
            for (String alias : List.of(files, batch)) {
                assertThat(fixture.usage
                                .aggregate(fixture.team, null, fixture.modelIds.get(alias))
                                .attempts())
                        .isZero();
            }
            assertThat(inference.finish(0)).isEmpty();
            assertThat(summaries.finish(1)).singleElement().satisfies(event -> {
                assertThat(event.propertyNames())
                        .containsExactlyInAnyOrder(
                                "schema_version", "occurred_at", "event_type", "job_kind", "job_status");
                assertThat(event.path("event_type").asText()).isEqualTo("job_terminal");
                assertThat(event.path("job_kind").asText()).isEqualTo("batch");
                assertThat(event.path("job_status").asText()).isEqualTo("completed");
                assertThat(event.toString()).doesNotContain(fixture.team, initial.callerId(), id, "request-1");
            });
        }
    }

    @Test
    void runsOwnedBatchAndFineTuningJobsOnDatedAndV1AzureResources() throws Exception {
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture();
                var exports = new LlmCloudUsageCapture(fixture.transport, fixture.usage);
                var summaries = new LlmCloudUsageCapture(fixture.transport, fixture.usage, false, true)) {
            for (String version : List.of("", "v1")) {
                boolean v1 = "v1".equals(version);
                fixture.onResource.set((exchange, path, body) -> azureReply(exchange, path, body, v1));
                var provider = fixture.provider(version, v1 ? ENTRA : "fixture-key");
                String files = fixture.alias(provider, LlmRegistry.Capability.FILES);
                String batch = fixture.alias(provider, LlmRegistry.Capability.BATCH);
                String tuning = fixture.alias(provider, LlmRegistry.Capability.FINE_TUNING);
                String caller = fixture.caller(files, batch, tuning);
                var restricted = new RestrictedCallers(fixture.caller(files), fixture.caller(batch, tuning));
                exerciseBatch(fixture, caller, fixture.caller(files, batch), restricted, version, v1);
                String fineTunePath = exerciseFineTuning(fixture, caller, restricted, tuning, version, v1);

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
            // Batch snapshots live in the job ledger. Polls and cancellations never synthesize inference.
            try (var connection = fixture.db.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT COUNT(*) FROM clever_llm_job WHERE team_id=? AND terminal=TRUE AND input_tokens=5 AND output_tokens=4")) {
                query.setString(1, fixture.team);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(2);
                }
            }
            assertThat(exports.finish(0)).isEmpty();
            var events = summaries.finish(3);
            assertThat(events).allSatisfy(row -> {
                assertThat(row.path("event_type").asText()).isEqualTo("job_terminal");
                assertThat(row.path("schema_version").asText()).isEqualTo("1.0");
                assertThat(java.time.Instant.parse(row.path("occurred_at").asText())
                                .toEpochMilli())
                        .isPositive();
                assertThat(row.toString())
                        .doesNotContain(
                                fixture.team, NATIVE_FINE_TUNE, "fixture-key", "rotated-fixture", "request-1", "你好");
            });
            assertThat(events)
                    .filteredOn(row -> "batch".equals(row.path("job_kind").asText()))
                    .hasSize(2)
                    .allSatisfy(row -> {
                        assertThat(row.propertyNames())
                                .containsExactlyInAnyOrder(
                                        "schema_version",
                                        "occurred_at",
                                        "event_type",
                                        "job_kind",
                                        "job_status",
                                        "batch_input_tokens",
                                        "batch_output_tokens");
                        assertThat(row.path("job_status").asText()).isEqualTo("completed");
                        assertThat(row.path("batch_input_tokens").longValue()).isEqualTo(5);
                        assertThat(row.path("batch_output_tokens").longValue()).isEqualTo(4);
                    });
            // The other cancellation failed its access check and must not publish a terminal event.
            assertThat(events)
                    .filteredOn(row -> "fine_tuning".equals(row.path("job_kind").asText()))
                    .singleElement()
                    .satisfies(row -> {
                        assertThat(row.propertyNames())
                                .containsExactlyInAnyOrder(
                                        "schema_version", "occurred_at", "event_type", "job_kind", "job_status");
                        assertThat(row.path("job_status").asText()).isEqualTo("cancelled");
                    });
        }
    }

    private static void exerciseBatch(
            AzureOpenAiMediaContractTest.Fixture fixture,
            String caller,
            String peer,
            RestrictedCallers restricted,
            String version,
            boolean v1)
            throws Exception {
        String fileId = upload(fixture, caller, version, v1, "batch", "batch.jsonl", BATCH_CONTENT);
        String request =
                """
                {"input_file_id":"%s","endpoint":"%s","completion_window":"24h"}
                """
                        .formatted(fileId, CHAT);
        json(fixture.gateway.post("/v1/batches", caller, request.replace(CHAT, "/v1/embeddings")), 400);
        assertThat(fixture.observed).isEmpty();

        json(fixture.gateway.post("/v1/batches", caller, request.replace(fileId, NATIVE_BATCH_INPUT)), 404);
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

        json(fixture.gateway.get("/v1/batches/" + NATIVE_BATCH, caller), 404);
        assertRestrictedJob(fixture, restricted, "/v1/batches", id);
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
        // A second team key with both grants can read the terminal snapshot without polling again.
        assertThat(json(fixture.gateway.get("/v1/batches/" + id, peer), 200)).isEqualTo(finished);
        assertThat(fixture.observed).isEmpty();
        assertRestrictedJob(fixture, restricted, "/v1/batches", id);
        json(fixture.gateway.get("/v1/files/" + NATIVE_BATCH_OUTPUT + "/content", caller), 404);
        String filesOnly = restricted.filesOnly();
        json(fixture.gateway.get("/v1/files/" + outputId + "/content", filesOnly), 404);
        var visible = json(fixture.gateway.get("/v1/files", filesOnly), 200).path("data");
        assertThat(visible.size()).isOne();
        assertThat(visible.path(0).path("id").asText()).isEqualTo(fileId);
        assertThat(fixture.observed).isEmpty();
        assertThat(fixture.gateway
                        .get("/v1/files/" + outputId + "/content", caller)
                        .body())
                .isEqualTo(OUTPUT_CONTENT);
        fixture.resourceWire("GET", "files/" + NATIVE_BATCH_OUTPUT + "/content", version, v1);
    }

    private static String exerciseFineTuning(
            AzureOpenAiMediaContractTest.Fixture fixture,
            String caller,
            RestrictedCallers restricted,
            String tuning,
            String version,
            boolean v1)
            throws Exception {
        String training = upload(fixture, caller, version, v1, "fine-tune", "training.jsonl", TRAINING_CONTENT);
        String request =
                """
                {"model":"%s","training_file":"%s","metadata":{"pipeline":"local"},"method":{
                 "type":"supervised","supervised":{"hyperparameters":{"n_epochs":2,"batch_size":"auto"}}}}
                """
                        .formatted(tuning, training);
        json(
                fixture.gateway.post("/v1/fine_tuning/jobs", caller, request.replace(training, NATIVE_TRAINING_FILE)),
                404);
        assertThat(fixture.observed).isEmpty();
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
        json(fixture.gateway.get("/v1/fine_tuning/jobs/" + NATIVE_FINE_TUNE, caller), 404);
        assertRestrictedJob(fixture, restricted, "/v1/fine_tuning/jobs", id);
        var running = json(fixture.gateway.get(path, caller), 200);
        assertThat(running.path("status").asText()).isEqualTo("running");
        fixture.resourceWire("GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE, version, v1);
        var events = json(fixture.gateway.get(path + "/events?limit=1", caller), 200);
        assertThat(events.path("has_more").booleanValue()).isTrue();
        String cursor = events.path("data").path(0).path("id").asText();
        assertThat(cursor).startsWith("ftevent-").isNotEqualTo(FIRST_EVENT);
        fixture.resourceWire("GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE + "/events?limit=1", version, v1);
        json(fixture.gateway.get(path + "/events?limit=1&after=" + FIRST_EVENT, caller), 400);
        for (String key : restricted.keys())
            json(fixture.gateway.get(path + "/events?limit=1&after=" + cursor, key), 403);
        assertThat(fixture.observed).isEmpty();
        var next = json(fixture.gateway.get(path + "/events?limit=1&after=" + cursor, caller), 200);
        assertThat(next.path("has_more").booleanValue()).isFalse();
        assertThat(next.path("data").path(0).path("id").asText()).isNotEqualTo(SECOND_EVENT);
        fixture.resourceWire(
                "GET", "fine_tuning/jobs/" + NATIVE_FINE_TUNE + "/events?limit=1&after=" + FIRST_EVENT, version, v1);
        return path;
    }

    private static void assertRestrictedJob(
            AzureOpenAiMediaContractTest.Fixture fixture, RestrictedCallers restricted, String collection, String id)
            throws Exception {
        for (String key : restricted.keys()) {
            var listing = json(fixture.gateway.get(collection, key), 200);
            assertThat(listing.path("data").isArray()).isTrue();
            assertThat(listing.path("data").size()).isZero();
            json(fixture.gateway.get(collection + "/" + id, key), 403);
            json(fixture.gateway.post(collection + "/" + id + "/cancel", key, "{}"), 403);
        }
        assertThat(fixture.observed).isEmpty();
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
            batchReply(exchange, "GET".equals(exchange.getRequestMethod()), v1, true);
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

    private static void batchReply(HttpExchange exchange, boolean completed, boolean v1, boolean reportUsage)
            throws IOException {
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
            if (reportUsage)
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
