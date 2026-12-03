package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class LlmSnapshotCallerTest {
    @Test
    void warmRequestsUseSnapshotAfterPoolClosesAndRejectStaleGeneration() throws Exception {
        String url = "jdbc:h2:mem:llm-caller-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-snapshot-caller-key"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        upstream.createContext("/v1", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        upstream.start();
        try (var writer = new JdbcStorageBackend(config(url), cipher);
                var reader = new JdbcStorageBackend(config(url), cipher);
                var http = HttpClient.newHttpClient()) {
            var stores = writer.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var provider = new LlmRegistry.Provider(
                    "provider",
                    team,
                    "provider",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var readStores = reader.stores();
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    readStores.require(ApiTokenStore.class),
                    readStores.require(IdentityStore.class),
                    new SessionTokenService(readStores.require(SessionTokenStore.class)));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var current = new AtomicReference<>(loader.load());
            var access = LlmCallerAccess.fromSystemWithSnapshot(
                    auth,
                    readStores.require(LlmCallerStore.class),
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    LlmOidcCallers.disabled(),
                    readStores.require(LlmRegistry.class),
                    readStores.require(LlmProviderAccountStore.class),
                    current::get,
                    null);
            var request = new GatewayRequest(
                    "GET",
                    "/v1/models",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null);
            reader.close();
            assertThat(access.discover(request))
                    .extracting(LlmCallerStore.Alias::name)
                    .containsExactly("chat");
            var stale = access.verify(request);
            var route = access.candidates(stale, "chat").getFirst();
            assertThat(access.<Integer>dispatch(stale, route, (id, model, adapter, endpoint, secret) -> {
                        assertThat(secret).isEqualTo("secret");
                        return http.send(
                                        HttpRequest.newBuilder(endpoint).build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode();
                    }))
                    .isEqualTo(204);
            registry.updateProvider(provider, true, "rotated");
            current.set(loader.load());
            assertThatThrownBy(() -> access.dispatch(stale, route, (id, model, adapter, endpoint, secret) -> {
                        calls.incrementAndGet();
                        return 0;
                    }))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(calls).hasValue(1);
            assertThat(access.<String>invoke(request, "chat", (id, model, adapter, endpoint, secret) -> secret))
                    .isEqualTo("rotated");
        } finally {
            upstream.stop(0);
        }
    }

    private static CleverConfig config(String url) throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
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
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
