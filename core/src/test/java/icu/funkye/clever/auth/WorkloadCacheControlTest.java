package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadCacheControlTest {
    @Test
    void workloadResponsesIncludingOneTimeCredentialAndErrorsAreNoStore() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:workload_cache_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (JdbcStorageBackend backend =
                new JdbcStorageBackend(h2Config(ds.getURL()), SecretCipher.fromBase64(Optional.empty()))) {
            JdbcIdentityStore identities = (JdbcIdentityStore) backend.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            UserRecord admin = identities.createUser("cache-admin", null, null, "hash", true, List.of());
            UserRecord viewer = identities.createUser("cache-viewer", null, null, "hash", false, List.of());
            LocalJwtService jwt = new LocalJwtService(Optional.of("workload-cache-control-test-secret-123456789"));
            SessionTokenService sessions =
                    new SessionTokenService(backend.stores().require(SessionTokenStore.class));
            AuthService auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    backend.stores().require(ApiTokenStore.class),
                    identities,
                    sessions);
            long now = Instant.now().getEpochSecond();
            String adminToken = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                    .token();
            JdbcWorkloadStore store = (JdbcWorkloadStore) backend.stores().require(WorkloadStore.class);
            WorkloadCredentialService credentials =
                    new WorkloadCredentialService(store, backend.stores().require(WorkloadCredentialStore.class));
            Router router = new Router();
            new WorkloadManagementApi(auth, store, credentials, null).register(router);

            assertNoStore(call(router, "GET", "/workloads", null, ""), 401);
            assertNoStore(call(router, "GET", "/workloads", viewerToken, ""), 403);
            assertNoStore(call(router, "POST", "/workloads", adminToken, "{}"), 400);
            assertNoStore(call(router, "GET", "/workloads/missing", adminToken, ""), 404);
            GatewayResponse created = call(
                    router,
                    "POST",
                    "/workloads",
                    adminToken,
                    "{\"name\":\"agent\",\"kind\":\"agent\",\"permissions\":[\"tools.read\"]}");
            assertNoStore(created, 201);
            String id = JsonMapper.builderWithJackson2Defaults()
                    .build()
                    .readTree(created.body())
                    .path("id")
                    .asText();
            String versioned = "/workloads/" + id + "/credentials/issue-versioned";
            assertNoStore(call(router, "POST", versioned, adminToken, "{\"name\":\"primary\"}"), 400);
            assertNoStore(
                    call(router, "POST", versioned, adminToken, "{\"name\":\"primary\",\"expected_version\":null}"),
                    400);
            assertNoStore(
                    call(router, "POST", versioned, viewerToken, "{\"name\":\"primary\",\"expected_version\":0}"), 403);
            assertNoStore(
                    call(router, "POST", versioned, adminToken, "{\"name\":\"primary\",\"expected_version\":1}"), 409);
            assertNoStore(
                    call(router, "POST", versioned, adminToken, "{\"name\":\"primary\",\"expected_version\":0.5}"),
                    400);
            assertThat(JsonMapper.builderWithJackson2Defaults()
                            .build()
                            .readTree(call(router, "GET", "/workloads/" + id + "/credentials", adminToken, "")
                                    .body())
                            .size())
                    .isZero();
            GatewayResponse issued = call(
                    router,
                    "POST",
                    versioned,
                    adminToken,
                    "{\"name\":\"primary\",\"ttl_seconds\":3600,\"expected_version\":0}");
            assertNoStore(issued, 201);
            assertThat(JsonMapper.builderWithJackson2Defaults()
                            .build()
                            .readTree(issued.body())
                            .path("token")
                            .asText())
                    .startsWith("cwk_");
            assertNoStore(
                    call(router, "POST", "/workloads/" + id + "/credentials", adminToken, "{\"name\":\"legacy\"}"),
                    201);
            Router legacyRoutes = new Router();
            legacyRoutes.post("/workloads/{id}/credentials", request -> GatewayResponse.empty(201));
            assertThat(legacyRoutes.lookup("POST", versioned)).isNull();
            assertNoStore(call(router, "PUT", "/workloads/" + id, adminToken, "{\"version\":999}"), 409);
            assertNoStore(call(router, "GET", "/workloads/" + id + "/credentials", adminToken, ""), 200);

            WorkloadStore broken = (WorkloadStore) Proxy.newProxyInstance(
                    WorkloadStore.class.getClassLoader(),
                    new Class<?>[] {WorkloadStore.class},
                    (proxy, method, args) -> {
                        throw new IllegalStateException("broken");
                    });
            Router failing = new Router();
            new WorkloadManagementApi(auth, broken, credentials, null).register(failing);
            // IllegalStateException maps to conflict; a separate runtime failure exercises the 500 branch.
            WorkloadStore unavailable = (WorkloadStore) Proxy.newProxyInstance(
                    WorkloadStore.class.getClassLoader(),
                    new Class<?>[] {WorkloadStore.class},
                    (proxy, method, args) -> {
                        throw new RuntimeException("broken");
                    });
            Router failed = new Router();
            new WorkloadManagementApi(auth, unavailable, credentials, null).register(failed);
            assertNoStore(call(failing, "GET", "/workloads", adminToken, ""), 409);
            assertNoStore(call(failed, "GET", "/workloads", adminToken, ""), 500);
        }
    }

    @Test
    void versionedIssuanceRejectsMismatchedAndImpersonatedStoresButKeepsLegacyPath() throws Exception {
        String a =
                "jdbc:h2:mem:workload_scope_a_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        String b =
                "jdbc:h2:mem:workload_scope_b_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (JdbcStorageBackend backendA =
                        new JdbcStorageBackend(h2Config(a), SecretCipher.fromBase64(Optional.empty()));
                JdbcStorageBackend backendB =
                        new JdbcStorageBackend(h2Config(b), SecretCipher.fromBase64(Optional.empty()))) {
            var identities = backendA.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var admin = identities.createUser("scope-admin", null, null, "hash", true, List.of());
            var jwt = new LocalJwtService(Optional.of("synthetic-workload-scope-signing-secret-123456789"));
            var sessions = new SessionTokenService(backendA.stores().require(SessionTokenStore.class));
            long now = Instant.now().getEpochSecond();
            String token = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    backendA.stores().require(ApiTokenStore.class),
                    identities,
                    sessions);
            var workloadsA = backendA.stores().require(WorkloadStore.class);
            var workloadsB = backendB.stores().require(WorkloadStore.class);
            var credentialsA = backendA.stores().require(WorkloadCredentialStore.class);
            var credentialsB = backendB.stores().require(WorkloadCredentialStore.class);
            workloadsA.create(new WorkloadRecord(
                    "w",
                    WorkloadKind.AGENT,
                    "agent",
                    Set.of("tools.read"),
                    Set.of(),
                    Set.of(),
                    true,
                    admin.id(),
                    1,
                    1,
                    0));
            workloadsB.create(new WorkloadRecord(
                    "w",
                    WorkloadKind.AGENT,
                    "agent",
                    Set.of("tools.execute"),
                    Set.of(),
                    Set.of(),
                    true,
                    admin.id(),
                    1,
                    1,
                    0));
            String path = "/workloads/w/credentials/issue-versioned";
            String body = "{\"name\":\"scope-test\",\"expected_version\":0}";
            Router crossed = new Router();
            new WorkloadManagementApi(auth, workloadsA, new WorkloadCredentialService(workloadsA, credentialsB), null)
                    .register(crossed);
            assertNoStore(call(crossed, "POST", path, token, body), 503);
            assertThat(credentialsB.list("w")).isEmpty();

            WorkloadStore impersonator = (WorkloadStore) Proxy.newProxyInstance(
                    WorkloadStore.class.getClassLoader(),
                    new Class<?>[] {WorkloadStore.class},
                    (proxy, method, args) -> method.invoke(workloadsA, args));
            Router impersonated = new Router();
            new WorkloadManagementApi(auth, impersonator, new WorkloadCredentialService(workloadsA, credentialsA), null)
                    .register(impersonated);
            assertNoStore(call(impersonated, "POST", path, token, body), 503);
            assertThat(credentialsA.list("w")).isEmpty();

            JdbcDataSource untrusted = new JdbcDataSource();
            untrusted.setURL(a);
            var untrustedStore = new JdbcWorkloadStore(untrusted);
            var untrustedCredentials = new icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore(untrusted);
            Router wrapped = new Router();
            new WorkloadManagementApi(
                            auth,
                            untrustedStore,
                            new WorkloadCredentialService(untrustedStore, untrustedCredentials),
                            null)
                    .register(wrapped);
            assertNoStore(call(wrapped, "POST", path, token, body), 503);
            assertThat(credentialsA.list("w")).isEmpty();

            JdbcDataSource rawB = new JdbcDataSource();
            rawB.setURL(b);
            AtomicInteger connections = new AtomicInteger();
            DataSource routing = (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getConnection") && (args == null || args.length == 0)) {
                            return (connections.incrementAndGet() == 1 ? untrusted : rawB).getConnection();
                        }
                        return method.invoke(untrusted, args);
                    });
            var routingWorkloads = new JdbcWorkloadStore(routing);
            var routingCredentials = new icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore(routing);
            Router routingDb = new Router();
            new WorkloadManagementApi(
                            auth,
                            routingWorkloads,
                            new WorkloadCredentialService(routingWorkloads, routingCredentials),
                            null)
                    .register(routingDb);
            assertNoStore(call(routingDb, "POST", path, token, body), 503);
            assertThat(connections).hasValue(0);
            assertThat(credentialsA.list("w")).isEmpty();
            assertThat(credentialsB.list("w")).isEmpty();

            Router trusted = new Router();
            new WorkloadManagementApi(auth, workloadsA, new WorkloadCredentialService(workloadsA, credentialsA), null)
                    .register(trusted);
            assertNoStore(call(trusted, "POST", path, token, body), 201);
            assertThat(credentialsA.list("w")).hasSize(1);
            // Legacy callers without an expected version retain their prior behavior.
            assertNoStore(call(crossed, "POST", "/workloads/w/credentials", token, "{\"name\":\"legacy\"}"), 201);
            assertThat(credentialsB.list("w")).hasSize(1);
        }
    }

    private static CleverConfig h2Config(String url) throws Exception {
        CleverConfig original = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "databaseMaxPoolSize" -> 5;
                default -> components[i].getAccessor().invoke(original);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static GatewayResponse call(Router router, String method, String path, String token, String body)
            throws Exception {
        var match = router.lookup(method, path);
        assertThat(match).isNotNull();
        Map<String, List<String>> headers = token == null
                ? Map.of("content-type", List.of("application/json"))
                : Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token));
        GatewayRequest request =
                new GatewayRequest(method, path, null, headers, body.getBytes(StandardCharsets.UTF_8), null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }
}
