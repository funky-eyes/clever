package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.configuration.ImportStatusRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Persisted JSON fixtures exercise the storage boundary independently of mapper versions. */
class JdbcJsonScopeRoundTripTest {
    @Test
    void tokenScopesReadExistingJsonAndPreserveNullTeams() throws Exception {
        var ds = database();
        var store = new JdbcApiTokenStore(ds);
        var original = new ApiTokenRecord(
                "jti", "subject", "name", Set.of("tools.read", "工具.read"), Set.of("team-a"), false, 1, 100, null);
        store.create(original);
        assertThat(store.find("jti")).contains(original);
        try (var c = ds.getConnection();
                var update =
                        c.prepareStatement("UPDATE clever_api_token SET permissions_json=?,teams_json=? WHERE jti=?")) {
            update.setString(1, "[\"legacy.read\",\"旧权限\"]");
            update.setString(2, "[\"legacy-team\"]");
            update.setString(3, "jti");
            assertThat(update.executeUpdate()).isEqualTo(1);
            var read = store.find("jti").orElseThrow();
            assertThat(read.permissions()).containsExactlyInAnyOrder("legacy.read", "旧权限");
            assertThat(read.teams()).containsExactly("legacy-team");
            update.setString(1, "[]");
            update.setNull(2, java.sql.Types.VARCHAR);
            assertThat(update.executeUpdate()).isEqualTo(1);
            var unrestricted = store.find("jti").orElseThrow();
            assertThat(unrestricted.permissions()).isEmpty();
            assertThat(unrestricted.teams()).isNull();
        }
    }

    @Test
    void workloadScopesReadExistingJson() throws Exception {
        var ds = database();
        var store = new JdbcWorkloadStore(ds);
        var original = new WorkloadRecord(
                "workload",
                WorkloadKind.AGENT,
                "agent",
                Set.of("tools.read", "工具.read"),
                Set.of("team-a"),
                Set.of(),
                true,
                "owner",
                1,
                1,
                1);
        store.create(original);
        assertThat(store.get("workload")).contains(original);
        try (var c = ds.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_workload SET permissions_json=?,teams_json=?,servers_json=? WHERE id=?")) {
            update.setString(1, "[\"legacy.read\",\"旧权限\"]");
            update.setString(2, "[\"legacy-team\"]");
            update.setString(3, "[]");
            update.setString(4, "workload");
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        var read = store.get("workload").orElseThrow();
        assertThat(read.permissions()).containsExactlyInAnyOrder("legacy.read", "旧权限");
        assertThat(read.teams()).containsExactly("legacy-team");
        assertThat(read.serverIds()).isEmpty();
    }

    @Test
    void serverTagsReadExistingJson() throws Exception {
        var ds = database();
        var store = new JdbcServerStore(ds);
        var tags = List.of("one", "标签", "quoted \"tag\"");
        store.create(new ServerRecord(
                "server",
                "server",
                null,
                null,
                tags,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                1,
                0));
        assertThat(store.get("server").orElseThrow().tags()).isEqualTo(tags);
        try (var c = ds.getConnection();
                var update = c.prepareStatement("UPDATE clever_server SET tags_json=? WHERE id=?")) {
            update.setString(1, "[\"legacy\",\"历史\"]");
            update.setString(2, "server");
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        assertThat(store.get("server").orElseThrow().tags()).containsExactly("legacy", "历史");
    }

    @Test
    void importDetailsReadExistingJson() throws Exception {
        var ds = database();
        var store = new JdbcImportStatusStore(ds);
        var errors = List.of("错误", "quoted \"error\"");
        var warnings = List.of("warning", "注意");
        var original = new ImportStatusRecord(
                "import", "subject", "finished", false, "update", 2, 2, 1, 0, 0, 1, errors, warnings, 1, 2, 2L);
        store.upsert(original);
        assertThat(store.get("import")).contains(original);
        try (var c = ds.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_import_status SET errors_json=?,warnings_json=? WHERE import_id=?")) {
            update.setString(1, "[\"legacy\",\"历史\"]");
            update.setString(2, "[]");
            update.setString(3, "import");
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        var read = store.get("import").orElseThrow();
        assertThat(read.errors()).containsExactly("legacy", "历史");
        assertThat(read.warnings()).isEmpty();
    }

    private static JdbcDataSource database() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:json_scope_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        return ds;
    }
}
