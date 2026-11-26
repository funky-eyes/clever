package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoleCatalogTest {
    @Test
    void platformViewerCanReadWorkloadsAndCredentialMetadataOnly() {
        assertThat(RoleCatalog.require("platform_viewer").permissions())
                .contains("workloads.read", "workloads.credentials.read")
                .doesNotContain(
                        "workloads.create",
                        "workloads.update",
                        "workloads.delete",
                        "workloads.credentials.create",
                        "workloads.credentials.revoke");
        assertThat(RoleCatalog.require("viewer").permissions())
                .doesNotContain("workloads.read", "workloads.credentials.read");
    }

    @Test
    void matchesCriticalContextForgeV107RoleDifferences() {
        assertThat(RoleCatalog.require("platform_admin").permissions()).containsExactly("*");
        assertThat(RoleCatalog.require("viewer").permissions()).contains("tools.execute");
        assertThat(RoleCatalog.require("platform_viewer").permissions()).doesNotContain("tools.execute");
        assertThat(RoleCatalog.require("team_admin").permissions()).contains("teams.manage_members");
        assertThat(RoleCatalog.require("developer").permissions()).doesNotContain("teams.manage_members");
        assertThat(RoleCatalog.require("team_admin").permissions())
                .contains("grpc.read", "grpc.create", "grpc.update", "grpc.delete", "grpc.invoke");
        assertThat(RoleCatalog.require("developer").permissions()).contains("grpc.read", "grpc.invoke");
        assertThat(RoleCatalog.require("viewer").permissions())
                .contains("grpc.read")
                .doesNotContain("grpc.invoke");
        assertThat(RoleCatalog.require("platform_viewer").permissions())
                .contains("grpc.read")
                .doesNotContain("grpc.invoke");
    }
}
