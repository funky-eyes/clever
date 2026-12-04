package icu.funkye.clever.snapshot;

import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcResourcePromptSnapshot;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Compile-time and reflection contract from outside the JDBC implementation package. */
class ResourcePromptPublicApiTest {
    @Test
    void viewIsReadableButCannotBeConstructedOrMutatedByCallers() throws Exception {
        assertThat(Modifier.isPublic(JdbcResourcePromptSnapshot.class.getModifiers()))
                .isTrue();
        assertThat(Modifier.isFinal(JdbcResourcePromptSnapshot.class.getModifiers()))
                .isTrue();
        assertThat(JdbcResourcePromptSnapshot.class.getConstructors()).isEmpty();
        assertThat(JdbcResourcePromptSnapshot.class
                                .getDeclaredMethod("load", java.sql.Connection.class, boolean.class)
                                .getModifiers()
                        & Modifier.PUBLIC)
                .isZero();
        assertThat(JdbcResourcePromptSnapshot.class.getDeclaredMethods())
                .filteredOn(m -> Modifier.isPublic(m.getModifiers()))
                .extracting(java.lang.reflect.Method::getName)
                .containsExactlyInAnyOrder(
                        "listResources",
                        "listPrompts",
                        "getResource",
                        "getPrompt",
                        "findResourcesByUri",
                        "findPromptsByName",
                        "listLocalResources",
                        "listLocalPrompts",
                        "findLocalResourceByUri",
                        "getLocalResource",
                        "findLocalPromptByName",
                        "getLocalPrompt",
                        "supportsLocalOnlyPromptGet",
                        "supportsLocalOnlyPromptGet",
                        "findLocalOnlyPromptByName",
                        "supportsLocalOnlyResourceRead",
                        "supportsLocalOnlyResourceRead",
                        "findLocalOnlyResourceByUri",
                        "hasLocalCatalog");
        assertThat(JdbcResourcePromptSnapshot.class
                        .getMethod("supportsLocalOnlyPromptGet", String.class)
                        .getReturnType())
                .isEqualTo(boolean.class);
        assertThat(JdbcResourcePromptSnapshot.class
                        .getMethod("supportsLocalOnlyResourceRead", String.class)
                        .getReturnType())
                .isEqualTo(boolean.class);
        assertThat(JdbcCompositeSnapshotLoader.class.getMethod(
                        "forVerifiedResourcePrompts", StoreRegistry.class, SecretCipher.class))
                .isNotNull();
    }

    // This method intentionally compiles from another package; all values remain defensive copies.
    @SuppressWarnings("unused")
    private static List<?> consume(JdbcCompositeSnapshotLoader.Snapshot snapshot) {
        JdbcResourcePromptSnapshot view = snapshot.resourcesAndPrompts();
        return view.listResources(false);
    }
}
