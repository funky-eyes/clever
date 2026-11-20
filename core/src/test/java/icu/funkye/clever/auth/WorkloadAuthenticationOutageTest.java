package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadAuthenticationOutageTest {
    @Test
    void validSessionWithUnavailableAuthenticationStoreReturnsNoStore503() throws Exception {
        var jwt = new LocalJwtService(Optional.of("synthetic-auth-outage-signing-secret-123456789"));
        long now = Instant.now().getEpochSecond();
        String validToken = jwt.issueSessionToken("synthetic-user", null, now, now + 300);
        SessionTokenStore unavailable = failing(SessionTokenStore.class);
        WorkloadStore workloads = failing(WorkloadStore.class);
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                failing(ApiTokenStore.class),
                failing(IdentityStore.class),
                new SessionTokenService(unavailable));
        var credentials = new WorkloadCredentialService(workloads, failing(WorkloadCredentialStore.class));
        var router = new Router();
        new WorkloadManagementApi(auth, workloads, credentials, null).register(router);

        GatewayResponse outage = call(router, validToken);
        assertThat(outage.status()).isEqualTo(503);
        assertThat(outage.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThat(new String(outage.body(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("Session catalog or identity store unavailable")
                .doesNotContain("synthetic database detail");
        GatewayResponse badToken = call(router, "invalid-token");
        assertThat(badToken.status()).isEqualTo(401);
        assertThat(badToken.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }

    private static GatewayResponse call(Router router, String token) throws Exception {
        String path = "/workloads";
        var match = router.lookup("GET", path);
        return match.handler()
                .handle(new GatewayRequest(
                                "GET",
                                path,
                                null,
                                Map.of("authorization", List.of("Bearer " + token)),
                                new byte[0],
                                null)
                        .withPathParams(match.pathParams()));
    }

    private static <T> T failing(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new IllegalStateException("synthetic database detail");
        }));
    }
}
