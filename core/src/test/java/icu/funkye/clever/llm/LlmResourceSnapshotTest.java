package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LlmResourceSnapshotTest {
    @Test
    void capturesInputsDeletedOutputsAndEventCursorsFromOneStore() throws Exception {
        String url = "jdbc:h2:mem:resource-snapshot-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var provider = new LlmRegistry.Provider(
                    "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
            registry.createProvider(provider, "secret");
            registry.createModel(new LlmRegistry.Model(
                    "files", team, "files", "provider", "native", true, 0, LlmRegistry.Capability.FILES));
            registry.createModel(new LlmRegistry.Model(
                    "job-model", team, "job", "provider", "native", true, 0, LlmRegistry.Capability.FINE_TUNING));
            long now = Instant.now().getEpochSecond();
            for (var token : List.of("both", "files-only", "job-only")) {
                var record = new ApiTokenRecord(
                        token, owner.id(), token, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
                var grants = token.equals("both")
                        ? Set.of("files", "job-model")
                        : token.equals("files-only") ? Set.of("files") : Set.of("job-model");
                stores.require(LlmCallerStore.class).issue(record, grants);
            }
            var files = stores.require(LlmFileStore.class);
            var input = new LlmFileStore.Entry(
                    "file-input",
                    team,
                    "files",
                    "files",
                    "provider",
                    0,
                    "native-input",
                    "input.jsonl",
                    "batch",
                    10,
                    now,
                    "processed",
                    null);
            var output = new LlmFileStore.Entry(
                    "file-output",
                    team,
                    "files",
                    "files",
                    "provider",
                    0,
                    "native-output",
                    "output.jsonl",
                    "batch_output",
                    12,
                    now,
                    "processed",
                    null);
            var visibleOutput = new LlmFileStore.Entry(
                    "file-visible",
                    team,
                    "files",
                    "files",
                    "provider",
                    0,
                    "native-visible",
                    "visible.jsonl",
                    "fine-tune-results",
                    12,
                    now,
                    "processed",
                    null);
            files.insert(input);
            var jobInput = new LlmJobStore.Input(input.id(), input.upstreamId(), input.alias(), input.modelId());
            var job = new LlmJobStore.Entry(
                    "job-id",
                    "fine_tuning",
                    team,
                    "both",
                    "job",
                    "job-model",
                    "provider",
                    0,
                    "native",
                    "native-job",
                    Map.of("input_file_id", jobInput),
                    now,
                    0,
                    new LlmJobStore.Snapshot("{}", "completed", true, null, null, null, null));
            var jobs = stores.require(LlmJobStore.class);
            jobs.insert(job, List.of(output, visibleOutput));
            jobs.rememberEvents(team, job.id(), Map.of("event-public", "event-native"));
            assertThat(files.remove(team, output.id())).isTrue();
            var snapshot =
                    JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores).load();
            assertThat(snapshot.files().get(input.id()).entry()).isEqualTo(input);
            assertThat(snapshot.files().get(output.id()).sourceJobId()).isEqualTo(job.id());
            assertThat(snapshot.files().get(output.id()).deleted()).isTrue();
            assertThat(snapshot.jobs()).containsEntry(job.id(), job);
            assertThat(snapshot.events().get(job.id())).containsEntry("event-public", "event-native");
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var auth = loader.load();
            assertThat(LlmResourceVisibility.job(snapshot, auth, team, "both", job.id(), now))
                    .isTrue();
            assertThat(LlmResourceVisibility.job(snapshot, auth, team, "job-only", job.id(), now))
                    .isFalse();
            assertThat(LlmResourceVisibility.file(snapshot, auth, team, "both", visibleOutput.id(), now))
                    .isTrue();
            assertThat(LlmResourceVisibility.file(snapshot, auth, team, "files-only", visibleOutput.id(), now))
                    .isFalse();
            assertThat(LlmResourceVisibility.file(snapshot, auth, team, "both", output.id(), now))
                    .isFalse();
            assertThat(LlmResourceVisibility.file(snapshot, auth, team, "files-only", input.id(), now))
                    .isTrue();
            var admin = identities.createUser("platform-owner", null, null, "hash", true, List.of());
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "platform-provider",
                            LlmRegistry.PLATFORM,
                            "platform-provider",
                            "http://127.0.0.1:1234/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "platform-files",
                    LlmRegistry.PLATFORM,
                    "platform-files",
                    "platform-provider",
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.FILES));
            stores.require(LlmCallerStore.class)
                    .issue(
                            new ApiTokenRecord(
                                    "platform-caller",
                                    admin.id(),
                                    "platform-caller",
                                    Set.of("llm.invoke"),
                                    Set.of(),
                                    true,
                                    now,
                                    now + 3600,
                                    null),
                            Set.of("platform-files"));
            var platformFile = new LlmFileStore.Entry(
                    "file-platform",
                    LlmRegistry.PLATFORM,
                    "platform-files",
                    "platform-files",
                    "platform-provider",
                    0,
                    "native-platform",
                    "platform.jsonl",
                    "batch",
                    10,
                    now,
                    "processed",
                    null);
            files.insert(platformFile);
            var platformSnapshot =
                    JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores).load();
            var platformAuth = loader.load();
            assertThat(LlmResourceVisibility.file(
                            platformSnapshot,
                            platformAuth,
                            LlmRegistry.PLATFORM,
                            "platform-caller",
                            platformFile.id(),
                            now))
                    .isTrue();
            assertThat(LlmResourceVisibility.file(
                            platformSnapshot, platformAuth, team, "platform-caller", input.id(), now))
                    .isFalse();
            stores.require(ApiTokenStore.class).revoke("platform-caller", admin.id(), false, now + 1);
            assertThat(LlmResourceVisibility.file(
                            platformSnapshot,
                            loader.load(),
                            LlmRegistry.PLATFORM,
                            "platform-caller",
                            platformFile.id(),
                            now))
                    .isFalse();
            stores.require(ApiTokenStore.class).revoke("both", owner.id(), false, now + 1);
            assertThat(LlmResourceVisibility.file(snapshot, loader.load(), team, "both", input.id(), now))
                    .isFalse();
            registry.updateProvider(provider, true, "rotated");
            assertThat(LlmResourceVisibility.file(snapshot, loader.load(), team, "files-only", input.id(), now))
                    .isFalse();
        }
    }
}
