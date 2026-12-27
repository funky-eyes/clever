package icu.funkye.clever;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;

class LlmBudgetWebhookStartupTest {
    @Test
    void runtimeSettingsAndProductionRoutesDeliverOneWebhookAndStopTheWorker(@TempDir Path directory) throws Exception {
        // The application loads RuntimeSettings once per process. Use a dedicated working directory and database.
        var output = directory.resolve("startup.log");
        var command = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        Startup.class.getName())
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        var environment = command.environment();
        environment.keySet().removeIf(key -> key.startsWith("CLEVER_"));
        environment.put(
                "CLEVER_CONFIG_FILE", directory.resolve("webhook.properties").toString());
        environment.put("CLEVER_DB_DIALECT", "h2");
        environment.put("CLEVER_DB_URL", "jdbc:h2:mem:alerts;MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        environment.put("CLEVER_DB_USER", "sa");
        environment.put("CLEVER_JWT_SECRET", "synthetic-integration-only-application-identity");
        environment.put("CLEVER_ENCRYPTION_KEY", "A".repeat(43) + "=");
        environment.put("CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS", "127.0.0.1");
        environment.put("CLEVER_LLM_BUDGET_WEBHOOK_BEARER", "synthetic-integration");
        var child = command.start();
        try {
            assertThat(child.waitFor(45, TimeUnit.SECONDS)).isTrue();
            var log = Files.readString(output);
            assertThat(child.exitValue()).as(log).isZero();
            assertThat(log).contains("DELIVERED AND STOPPED").doesNotContain("synthetic-integration");
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    public static final class Startup {
        public static void main(String[] args) throws Exception {
            var sink = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var auth = new AtomicReference<String>();
            var key = new AtomicReference<String>();
            var calls = new AtomicInteger();
            sink.createContext("/alerts", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    calls.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            sink.start();
            try (var lifecycle = new ApplicationLifecycle()) {
                Files.writeString(
                        Path.of(System.getenv("CLEVER_CONFIG_FILE")),
                        "clever.llm.budget.webhook.url=http://127.0.0.1:"
                                + sink.getAddress().getPort() + "/alerts\n"
                                + "clever.llm.budget.webhook.bearer=ignored invalid file value\n");
                var core = ApplicationComponents.openCore(lifecycle);
                var identity = ApplicationComponents.openIdentity(core, lifecycle);
                var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
                var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
                var routes = ApplicationRoutes.create(core, identity, gateway, plugins, lifecycle);
                var notifier = routes.budgetNotifier();
                assertThat(notifier).isNotNull();
                String team = identity.identities()
                        .createTeam("alerts", "", null, List.of())
                        .id();
                var registry = core.stores().require(LlmRegistry.class);
                registry.createProvider(
                        new LlmRegistry.Provider(
                                "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                        null);
                var model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 0);
                registry.createModel(model);
                var usage = core.stores().require(LlmUsageStore.class);
                var spend = usage.spend();
                var rate = new BigDecimal("1000000");
                var usd = LlmSpendStore.Currency.USD;
                spend.replacePricing(
                        "provider", "wire", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
                spend.replaceScopedBudget(
                        team,
                        LlmSpendStore.Scope.PROVIDER,
                        "provider",
                        new LlmSpendStore.ScopedBudget(
                                0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of(100)));
                var attempt = new LlmUsageStore.Key("attempt", 1);
                assertThat(usage.begin(attempt, "caller", model, false, System.currentTimeMillis()))
                        .isTrue();
                assertThat(usage.finish(attempt, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                        .isTrue();
                notifier.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                LlmSpendStore.Alert alert;
                do {
                    alert = spend.alerts(team, 2).getFirst();
                    if (alert.status() == LlmSpendStore.AlertStatus.DELIVERED) break;
                    Thread.sleep(10);
                } while (System.nanoTime() < deadline);
                assertThat(alert.status()).isEqualTo(LlmSpendStore.AlertStatus.DELIVERED);
                assertThat(alert.attempts()).isOne();
                assertThat(auth.get()).isEqualTo("Bearer synthetic-integration");
                assertThat(key.get()).isEqualTo(alert.id());
            } finally {
                sink.stop(0);
            }
            assertThat(calls).hasValue(1);
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().equals("clever-llm-budget-notifier")) {
                    thread.join(1000);
                    assertThat(thread.isAlive()).isFalse();
                }
            }
            System.out.println("DELIVERED AND STOPPED");
        }
    }
}
