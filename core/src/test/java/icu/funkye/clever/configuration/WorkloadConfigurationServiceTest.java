package icu.funkye.clever.configuration;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.auth.WorkloadStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadConfigurationServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void exportIsDeterministicAndNeverContainsCredentials() throws Exception {
        MemoryStore store = new MemoryStore();
        store.create(new WorkloadRecord(
                "11111111-1111-1111-1111-111111111111",
                WorkloadKind.AGENT,
                "Finance Agent",
                Set.of("tools.execute", "finance.read"),
                Set.of("team-b", "team-a"),
                Set.of("server-b", "server-a"),
                true,
                "creator-1",
                10,
                20,
                0));
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);

        ObjectNode exported = service.export(true);

        assertThat(exported.path("schema").asText()).isEqualTo(WorkloadConfigurationService.SCHEMA);
        assertThat(exported.path("credentials_included").asBoolean()).isFalse();
        ObjectNode workload = (ObjectNode) exported.path("workloads").get(0);
        assertThat(workload.path("permissions").toString()).isEqualTo("[\"finance.read\",\"tools.execute\"]");
        assertThat(workload.path("teams").toString()).isEqualTo("[\"team-a\",\"team-b\"]");
        assertThat(workload.path("servers").toString()).isEqualTo("[\"server-a\",\"server-b\"]");
        assertThat(workload.path("all_servers").asBoolean()).isFalse();
        assertThat(workload.toString()).doesNotContain("credential", "token", "secret", "creator-1", "secret_hash");
    }

    @Test
    void exportedRepresentationCanBeImportedWithoutRewritingScopeFlags() throws Exception {
        MemoryStore source = new MemoryStore();
        source.create(new WorkloadRecord(
                "44444444-4444-4444-4444-444444444444",
                WorkloadKind.AGENT,
                "Scoped Agent",
                Set.of("tools.execute"),
                Set.of("finance"),
                Set.of("server-a"),
                true,
                "source-admin",
                1,
                1,
                0));
        ObjectNode exported = new WorkloadConfigurationService(source).export(true);
        MemoryStore target = new MemoryStore();

        WorkloadConfigurationService.ApplyResult result = new WorkloadConfigurationService(target)
                .apply(admin(), exported, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(result.status()).isEqualTo("completed");
        WorkloadRecord restored = target.findByName("Scoped Agent").orElseThrow();
        assertThat(restored.teams()).containsExactly("finance");
        assertThat(restored.serverIds()).containsExactly("server-a");
    }

    @Test
    void dryRunRejectsUnknownVirtualServerReferences() throws Exception {
        ValidatingStore store = new ValidatingStore(Set.of("server-a"));
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        ObjectNode data = importData("Finance Agent");
        ObjectNode item = (ObjectNode) data.path("workloads").get(0);
        item.remove("servers");
        item.putArray("servers").add("server-missing");

        WorkloadConfigurationService.Plan plan =
                service.dryRun(admin(), data, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(value -> value.contains("Unknown Virtual Server: server-missing"));
        assertThat(store.list(true)).isEmpty();
    }

    @Test
    void importRejectsCredentialMaterialInsteadOfSilentlyIgnoringIt() throws Exception {
        MemoryStore store = new MemoryStore();
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        ObjectNode data = importData("Finance Agent");
        data.putArray("credentials").addObject().put("token", "cwk_secret");

        WorkloadConfigurationService.Plan plan =
                service.dryRun(admin(), data, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(value -> value.contains("credential material"));
        assertThat(store.list(true)).isEmpty();
    }

    @Test
    void updateRoundTripPreservesLocalCreatorAndServerScope() throws Exception {
        MemoryStore store = new MemoryStore();
        store.create(new WorkloadRecord(
                "22222222-2222-2222-2222-222222222222",
                WorkloadKind.AGENT,
                "Finance Agent",
                Set.of("old.permission"),
                Set.of("legacy"),
                Set.of("old-server"),
                true,
                "original-creator",
                100,
                100,
                0));
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        ObjectNode data = importData("Finance Agent");
        ObjectNode item = (ObjectNode) data.path("workloads").get(0);
        item.put("kind", "application");
        item.putArray("permissions").add("tools.execute").add("finance.read");
        item.remove("teams");
        item.put("all_teams", true);
        item.remove("servers");
        item.putArray("servers").add("server-a").add("server-b");
        item.put("enabled", false);

        WorkloadConfigurationService.ApplyResult result =
                service.apply(admin(), data, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.updated()).isEqualTo(1);
        WorkloadRecord updated = store.findByName("Finance Agent").orElseThrow();
        assertThat(updated.kind()).isEqualTo(WorkloadKind.APPLICATION);
        assertThat(updated.permissions()).containsExactlyInAnyOrder("tools.execute", "finance.read");
        assertThat(updated.teams()).isNull();
        assertThat(updated.serverIds()).containsExactlyInAnyOrder("server-a", "server-b");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.createdBy()).isEqualTo("original-creator");
        assertThat(updated.createdAt()).isEqualTo(100);
        assertThat(updated.version()).isEqualTo(1);
    }

    @Test
    void explicitAllServersRoundTripsAsUnrestricted() throws Exception {
        MemoryStore store = new MemoryStore();
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        ObjectNode data = importData("Global Agent");
        ObjectNode item = (ObjectNode) data.path("workloads").get(0);
        item.remove("servers");
        item.put("all_servers", true);

        WorkloadConfigurationService.ApplyResult result =
                service.apply(admin(), data, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(result.status()).isEqualTo("completed");
        WorkloadRecord created = store.findByName("Global Agent").orElseThrow();
        assertThat(created.serverIds()).isNull();
        assertThat(service.export(true)
                        .path("workloads")
                        .get(0)
                        .path("all_servers")
                        .asBoolean())
                .isTrue();
    }

    @Test
    void applyRechecksWritePermissionAfterDryRunRace() throws Exception {
        WorkloadRecord raced = new WorkloadRecord(
                "33333333-3333-3333-3333-333333333333",
                WorkloadKind.AGENT,
                "Finance Agent",
                Set.of("old.permission"),
                Set.of("finance"),
                Set.of("server-a"),
                true,
                "other-admin",
                1,
                1,
                0);
        RacingStore store = new RacingStore(raced);
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        Principal createOnly =
                new Principal("creator", CredentialType.SESSION, Set.of("workloads.create"), Map.of(), null, false);

        WorkloadConfigurationService.ApplyResult result = service.apply(
                createOnly, importData("Finance Agent"), WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.errors()).anyMatch(value -> value.contains("workloads.update"));
        assertThat(store.get(raced.id()).orElseThrow().permissions()).containsExactly("old.permission");
        assertThat(store.get(raced.id()).orElseThrow().serverIds()).containsExactly("server-a");
    }

    @Test
    void oversizedImportFailsBeforeCatalogLookups() throws Exception {
        CountingStore store = new CountingStore();
        WorkloadConfigurationService service = new WorkloadConfigurationService(store);
        ObjectNode data = JSON.createObjectNode().put("schema", WorkloadConfigurationService.SCHEMA);
        ArrayNode values = data.putArray("workloads");
        for (int i = 0; i < 1001; i++) values.add(workload("agent-" + i));

        WorkloadConfigurationService.Plan plan =
                service.dryRun(admin(), data, WorkloadConfigurationService.ConflictStrategy.UPDATE);

        assertThat(plan.valid()).isFalse();
        assertThat(plan.total()).isEqualTo(1001);
        assertThat(plan.errors()).anyMatch(value -> value.contains("maximum of 1000"));
        assertThat(store.findCalls).isZero();
    }

    private static Principal admin() {
        return new Principal("admin-1", CredentialType.SESSION, Set.of("*"), Map.of(), null, true);
    }

    private static ObjectNode importData(String name) {
        ObjectNode data = JSON.createObjectNode();
        data.put("schema", WorkloadConfigurationService.SCHEMA);
        data.putArray("workloads").add(workload(name));
        return data;
    }

    private static ObjectNode workload(String name) {
        ObjectNode item = JSON.createObjectNode();
        item.put("kind", "agent");
        item.put("name", name);
        item.putArray("permissions").add("tools.execute");
        item.putArray("teams").add("finance");
        item.putArray("servers").add("server-a");
        item.put("enabled", true);
        return item;
    }

    private static class MemoryStore implements WorkloadStore {
        final Map<String, WorkloadRecord> values = new LinkedHashMap<>();

        @Override
        public WorkloadRecord create(WorkloadRecord record) {
            if (values.containsKey(record.id())
                    || findByNameUnchecked(record.name()).isPresent()) {
                throw new IllegalStateException("duplicate workload");
            }
            values.put(record.id(), record);
            return record;
        }

        @Override
        public Optional<WorkloadRecord> get(String id) {
            return Optional.ofNullable(values.get(id));
        }

        @Override
        public Optional<WorkloadRecord> findByName(String name) {
            return findByNameUnchecked(name);
        }

        @Override
        public List<WorkloadRecord> list(boolean includeDisabled) {
            List<WorkloadRecord> result = new ArrayList<>();
            for (WorkloadRecord value : values.values()) if (includeDisabled || value.enabled()) result.add(value);
            result.sort(Comparator.comparing(WorkloadRecord::name).thenComparing(WorkloadRecord::id));
            return List.copyOf(result);
        }

        @Override
        public WorkloadRecord update(WorkloadRecord record, long expectedVersion) {
            WorkloadRecord current = values.get(record.id());
            if (current == null || current.version() != expectedVersion)
                throw new IllegalStateException("version conflict");
            WorkloadRecord updated = new WorkloadRecord(
                    record.id(),
                    record.kind(),
                    record.name(),
                    record.permissions(),
                    record.teams(),
                    record.serverIds(),
                    record.enabled(),
                    record.createdBy(),
                    record.createdAt(),
                    record.updatedAt(),
                    expectedVersion + 1);
            values.put(updated.id(), updated);
            return updated;
        }

        @Override
        public boolean delete(String id) {
            return values.remove(id) != null;
        }

        Optional<WorkloadRecord> findByNameUnchecked(String name) {
            if (name == null) return Optional.empty();
            String target = name.trim().toLowerCase(Locale.ROOT);
            return values.values().stream()
                    .filter(value -> value.name().toLowerCase(Locale.ROOT).equals(target))
                    .findFirst();
        }
    }

    private static final class ValidatingStore extends MemoryStore {
        private final Set<String> validServerIds;

        ValidatingStore(Set<String> validServerIds) {
            this.validServerIds = Set.copyOf(validServerIds);
        }

        @Override
        public void validateServerScope(Set<String> serverIds) {
            if (serverIds == null) return;
            for (String serverId : serverIds) {
                if (!validServerIds.contains(serverId))
                    throw new IllegalArgumentException("Unknown Virtual Server: " + serverId);
            }
        }
    }

    private static final class RacingStore extends MemoryStore {
        private final WorkloadRecord raced;
        private int finds;

        RacingStore(WorkloadRecord raced) {
            this.raced = raced;
        }

        @Override
        public Optional<WorkloadRecord> findByName(String name) {
            finds++;
            if (finds == 1) return Optional.empty();
            values.putIfAbsent(raced.id(), raced);
            return super.findByNameUnchecked(name);
        }
    }

    private static final class CountingStore extends MemoryStore {
        int findCalls;

        @Override
        public Optional<WorkloadRecord> findByName(String name) {
            findCalls++;
            return super.findByNameUnchecked(name);
        }
    }
}
