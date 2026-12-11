package icu.funkye.clever.plugins;

import icu.funkye.clever.audit.*;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.plugins.builtin.RateLimiterPlugin;
import icu.funkye.clever.ratelimit.*;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class BoundRateSecurityAuditTest {
    @Test
    void enforcingBoundQuotaIsRecordedButPermissiveAndUnavailableBackendAreNot() throws Exception {
        var records = Collections.synchronizedList(new ArrayList<AuditRecord>());
        AuditTrailStore sink = new AuditTrailStore() {
            public void append(AuditRecord record) {
                records.add(record);
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.copyOf(records);
            }
        };
        var broken = new AtomicBoolean();
        RateLimitStore counters = new RateLimitStore() {
            public RateLimitResult acquire(
                    String p, String s, long now, int limit, long period, int burst, RateLimitAlgorithm algorithm) {
                if (broken.get()) throw new IllegalStateException("secret-store-failure");
                return new RateLimitResult(false, 0, now / 1000 + 10);
            }

            public int deleteExpired(long now) {
                return 0;
            }
        };
        var mode = new AtomicReference<>(PluginMode.ENFORCE);
        ToolPluginBindingStore bindings = new ToolPluginBindingStore() {
            public List<Binding> resolve(Set<String> teams, String name) {
                return List.of(new Binding(
                        "b",
                        "team",
                        "tool",
                        "RateLimiterPlugin",
                        mode.get(),
                        10,
                        "{\"by_user\":\"1/m\",\"backend\":\"memory\",\"fail_mode\":\"closed\"}",
                        null,
                        1,
                        "actor",
                        1,
                        "actor",
                        0));
            }

            public List<Binding> upsert(List<Seed> seeds, List<PruneScope> scopes, String actor) {
                throw new UnsupportedOperationException();
            }

            public List<Binding> list(String team, String reference) {
                throw new UnsupportedOperationException();
            }

            public Optional<Binding> deleteById(String id) {
                throw new UnsupportedOperationException();
            }

            public List<Binding> deleteByReference(String reference) {
                throw new UnsupportedOperationException();
            }
        };
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of("tools.execute"), Set.of("team"), false);
        try (var queue = new DataPlaneAuditService(
                        new AuditTrailService(sink, null), new DataPlaneAuditSettings(false));
                var pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(new RateLimiterPlugin(counters))),
                        new PluginExecutionSettings(Duration.ofSeconds(2), 4),
                        bindings)) {
            var audit = new SecurityAuditService(queue, true, false);
            var handler = audit.decisions(SecurityAuditService.Operation.APPBRIDGE, ignored -> {
                try {
                    pipeline.beforeTool(
                            "tool",
                            JsonMapper.builderWithJackson2Defaults().build().createObjectNode(),
                            principal,
                            null,
                            "app",
                            "team");
                    return GatewayResponse.empty(200);
                } catch (PluginExecutionException e) {
                    return GatewayResponse.empty(403);
                }
            });
            assertThat(handler.handle(null).status()).isEqualTo(403);
            mode.set(PluginMode.PERMISSIVE);
            assertThat(handler.handle(null).status()).isEqualTo(200);
            mode.set(PluginMode.ENFORCE);
            broken.set(true);
            assertThat(handler.handle(null).status()).isEqualTo(403);
        }
        assertThat(records).singleElement().satisfies(event -> {
            assertThat(event.resourceName()).isEqualTo("appbridge");
            assertThat(event.contextJson())
                    .contains("quota_exceeded")
                    .doesNotContain("http_status", "secret-store-failure");
        });
    }
}
