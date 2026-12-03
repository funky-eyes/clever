package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Objects;

/** Builds authentication, catalog and enabled policy state from one primary consistent-read transaction. */
public final class JdbcCompositeSnapshotLoader {
    public record Snapshot(
            JdbcAuthenticationSnapshotLoader.Snapshot authentication,
            JdbcGatewayToolSnapshotLoader.Snapshot catalog,
            JdbcPluginPolicySnapshotLoader.Snapshot pluginPolicy,
            JdbcGovernanceSnapshotLoader.Snapshot governancePolicy,
            JdbcResourcePromptSnapshot resourcesAndPrompts) {
        public Snapshot(
                JdbcAuthenticationSnapshotLoader.Snapshot authentication,
                JdbcGatewayToolSnapshotLoader.Snapshot catalog) {
            this(authentication, catalog, null, null, null);
        }

        public Snapshot(
                JdbcAuthenticationSnapshotLoader.Snapshot authentication,
                JdbcGatewayToolSnapshotLoader.Snapshot catalog,
                JdbcPluginPolicySnapshotLoader.Snapshot pluginPolicy) {
            this(authentication, catalog, pluginPolicy, null, null);
        }

        public Snapshot(
                JdbcAuthenticationSnapshotLoader.Snapshot authentication,
                JdbcGatewayToolSnapshotLoader.Snapshot catalog,
                JdbcPluginPolicySnapshotLoader.Snapshot pluginPolicy,
                JdbcGovernanceSnapshotLoader.Snapshot governancePolicy) {
            this(authentication, catalog, pluginPolicy, governancePolicy, null);
        }

        public Snapshot {
            Objects.requireNonNull(authentication);
            Objects.requireNonNull(catalog);
        }

        /** Conservative full-data equality used only by a background refresh. */
        public boolean sameData(Snapshot other) {
            return other != null
                    && authentication.sameData(other.authentication)
                    && catalog.sameData(other.catalog)
                    && (resourcesAndPrompts == null
                            ? other.resourcesAndPrompts == null
                            : resourcesAndPrompts.sameData(other.resourcesAndPrompts))
                    && pluginPolicy != null
                    && pluginPolicy.equals(other.pluginPolicy)
                    && governancePolicy != null
                    && governancePolicy.available()
                    && governancePolicy.equals(other.governancePolicy);
        }
    }

    private final DataSource primary;
    private final JdbcAuthenticationSnapshotLoader authentication;
    private final JdbcGatewayToolSnapshotLoader catalog;
    private final boolean workloadEnabled;
    private final JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities;
    private final JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities;
    private final boolean includeResourcePromptSnapshot;
    private final boolean resourcePromptListsOnly;
    private final boolean localCatalogEnabled;

    /** Caller must verify every store belongs to the same authoritative JDBC transaction domain. */
    public static JdbcCompositeSnapshotLoader withOidcCandidates(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities,
            JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities) {
        return new JdbcCompositeSnapshotLoader(
                primary,
                cipher,
                capabilities,
                workloadEnabled,
                pluginCapabilities,
                governanceCapabilities,
                false,
                false,
                true);
    }

    /** Opt in only after verifying that all participating stores share the same transaction domain. */
    public static JdbcCompositeSnapshotLoader forVerifiedResourcePrompts(StoreRegistry stores, SecretCipher cipher) {
        var domain = JdbcCompositeSnapshotStoreDomain.verify(stores);
        var plugins = JdbcPluginSnapshotStoreDomain.verify(stores, domain.primary());
        var governance = JdbcGovernanceSnapshotStoreDomain.verify(stores, domain.primary());
        return new JdbcCompositeSnapshotLoader(
                domain.primary(), cipher, domain.capabilities(), domain.workload(), plugins, governance, true);
    }

    /** An independent coherent generation for list requests; exact lookups remain unavailable. */
    public static JdbcCompositeSnapshotLoader forVerifiedResourcePromptLists(
            StoreRegistry stores, SecretCipher cipher) {
        return forVerifiedResourcePromptLists(stores, cipher, false);
    }

    /** Load OIDC candidates in the same transaction as the local catalog and policy. */
    public static JdbcCompositeSnapshotLoader forVerifiedResourcePromptLists(
            StoreRegistry stores, SecretCipher cipher, boolean includeOidcCandidates) {
        var domain = JdbcCompositeSnapshotStoreDomain.verify(stores);
        var plugins = JdbcPluginSnapshotStoreDomain.verify(stores, domain.primary());
        var governance = JdbcGovernanceSnapshotStoreDomain.verify(stores, domain.primary());
        return new JdbcCompositeSnapshotLoader(
                domain.primary(),
                cipher,
                domain.capabilities(),
                domain.workload(),
                plugins,
                governance,
                true,
                true,
                includeOidcCandidates);
    }

    public JdbcCompositeSnapshotLoader(
            DataSource primary, SecretCipher cipher, JdbcToolDiscoverySnapshotData.Capabilities capabilities) {
        this(primary, cipher, capabilities, true);
    }

    public JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled) {
        this(primary, cipher, capabilities, workloadEnabled, null);
    }

    public JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities) {
        this(primary, cipher, capabilities, workloadEnabled, pluginCapabilities, null);
    }

    public JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities,
            JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities) {
        this(primary, cipher, capabilities, workloadEnabled, pluginCapabilities, governanceCapabilities, false);
    }

    /** Test-only opt-in until the data-plane capability and stricter hash behavior are accepted. */
    JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities,
            JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities,
            boolean includeResourcePromptSnapshot) {
        this(
                primary,
                cipher,
                capabilities,
                workloadEnabled,
                pluginCapabilities,
                governanceCapabilities,
                includeResourcePromptSnapshot,
                false,
                false);
    }

    private JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities,
            JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities,
            boolean includeResourcePromptSnapshot,
            boolean resourcePromptListsOnly) {
        this(
                primary,
                cipher,
                capabilities,
                workloadEnabled,
                pluginCapabilities,
                governanceCapabilities,
                includeResourcePromptSnapshot,
                resourcePromptListsOnly,
                false);
    }

    private JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled,
            JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities,
            JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities,
            boolean includeResourcePromptSnapshot,
            boolean resourcePromptListsOnly,
            boolean includeOidcCandidates) {
        this.primary = Objects.requireNonNull(primary);
        this.authentication = new JdbcAuthenticationSnapshotLoader(
                primary, () -> java.time.Instant.now().getEpochSecond(), includeOidcCandidates);
        this.catalog = new JdbcGatewayToolSnapshotLoader(primary, cipher, capabilities);
        this.workloadEnabled = workloadEnabled;
        this.pluginCapabilities = pluginCapabilities;
        this.governanceCapabilities = governanceCapabilities;
        this.includeResourcePromptSnapshot = includeResourcePromptSnapshot;
        this.resourcePromptListsOnly = resourcePromptListsOnly;
        this.localCatalogEnabled = capabilities.localTools();
    }

    public Snapshot load() throws Exception {
        try (Connection connection = primary.getConnection()) {
            connection.setReadOnly(true);
            // H2 repeatable read does not establish one snapshot across tables that are first
            // accessed at different times. Its serializable mode supplies that stronger view.
            int isolation = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    ? Connection.TRANSACTION_SERIALIZABLE
                    : Connection.TRANSACTION_REPEATABLE_READ;
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation) {
                throw new IllegalStateException("Consistent snapshot isolation required");
            }
            connection.setAutoCommit(false);
            try {
                var catalogSnapshot = catalog.load(connection);
                var authenticationSnapshot = authentication.load(connection);
                if (workloadEnabled) {
                    authenticationSnapshot =
                            authenticationSnapshot.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(
                                    connection, java.time.Instant.now().getEpochSecond()));
                }
                var pluginPolicy = pluginCapabilities == null
                        ? null
                        : JdbcPluginPolicySnapshotLoader.load(connection, pluginCapabilities);
                pluginPolicy = JdbcResolvedToolPolicyLoader.resolve(connection, catalogSnapshot, pluginPolicy);
                pluginPolicy = JdbcResolvedAgentPolicyLoader.resolve(connection, catalogSnapshot, pluginPolicy);
                var governancePolicy = governanceCapabilities == null
                        ? null
                        : JdbcGovernanceSnapshotLoader.load(connection, governanceCapabilities);
                var resourcesAndPrompts = includeResourcePromptSnapshot
                        ? resourcePromptListsOnly
                                ? JdbcResourcePromptSnapshot.loadLists(connection, localCatalogEnabled)
                                : JdbcResourcePromptSnapshot.load(connection, localCatalogEnabled)
                        : null;
                Snapshot result = new Snapshot(
                        authenticationSnapshot, catalogSnapshot, pluginPolicy, governancePolicy, resourcesAndPrompts);
                connection.commit();
                return result;
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcCompositeSnapshotLoader.java:243",
                        failure);
                try {
                    connection.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcCompositeSnapshotLoader.java:249",
                            rollback);
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }
}
