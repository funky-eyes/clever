package icu.funkye.clever;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the Docker inventory example through the production routes, including the workload scope. */
class InventoryWorkloadHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String READ = "check_inventory";
    private static final String WRITE = "reserve_item";

    @Test
    void readOnlyInventoryWorkloadCannotReserveThroughAnUnlistedToolRootOrAnotherPublicServer() throws Exception {
        var calls = new ConcurrentLinkedQueue<String>();
        var writes = new AtomicInteger();
        var inventory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        inventory.createContext("/", exchange -> {
            try (exchange) {
                String method = exchange.getRequestMethod();
                calls.add(method + " " + exchange.getRequestURI());
                int count = method.equals("POST") ? writes.incrementAndGet() : writes.get();
                byte[] stock =
                        JSON.writeValueAsBytes(Map.of("item", "notebook", "available", 12 - count, "writes", count));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, stock.length);
                exchange.getResponseBody().write(stock);
            }
        });
        inventory.start();
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config());
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var owner = identity.identities().createUser("inventory-owner", null, null, "unused", true, List.of());
            long now = Instant.now().getEpochSecond();
            String admin = identity.sessions()
                    .issue(identity.jwt(), owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var routes = ApplicationRoutes.create(core, identity, gateway, plugins, lifecycle);
            try (var http = new NettyHttp1TestServer(routes.router())) {
                int port = inventory.getAddress().getPort();
                var ids = importInventory(http, admin, port, core);
                String reader = server(http, admin, "inventory-reader", ids.get(READ));
                String writer = server(http, admin, "inventory-writer", ids.get(WRITE));
                String token = issueReader(http, admin, reader);
                String readerPath = "/servers/" + reader + "/mcp";
                String writerPath = "/servers/" + writer + "/mcp";

                var listed = awaitReader(http, readerPath, token);
                assertThat(listed.hasNonNull("nextCursor")).isFalse();
                assertThat(listed.path("tools").size()).isOne();
                assertThat(listed.at("/tools/0/name").asText()).isEqualTo(READ);
                assertThat(calls).isEmpty();
                assertStock(mcp(http, readerPath, token, READ), 0);

                assertReaderScope(http, token, readerPath, writerPath);
                String unauthorized = inventorySpec(port, "another_read", "another_write");
                assertThat(response(http.post("/tools/import-openapi", token, unauthorized), 403)
                                .path("detail")
                                .asText())
                        .contains("tools.create");
                assertThat(core.localCatalog().findToolByName("another_read")).isEmpty();
                assertThat(core.localCatalog().findToolByName("another_write")).isEmpty();
                assertThat(calls).containsExactly("GET /inventory");
                assertStock(mcp(http, readerPath, token, READ), 0);

                // Positive control: the public writer really exists and the imported POST can change stock.
                assertStock(mcp(http, writerPath, admin, WRITE), 1);
                assertThat(calls).containsExactly("GET /inventory", "GET /inventory", "POST /inventory");
                assertThat(writes).hasValue(1);
            }
        } finally {
            inventory.stop(0);
        }
    }

    private static Map<String, String> importInventory(
            NettyHttp1TestServer http, String admin, int port, ApplicationComponents.Core core) throws Exception {
        String spec = inventorySpec(port, READ, WRITE);
        var imported = response(http.post("/tools/import-openapi", admin, spec), 201);
        assertThat(imported.path("created").asInt()).isEqualTo(2);
        assertThat(imported.path("atomic").asBoolean()).isTrue();
        var ids = new HashMap<String, String>();
        for (var tool : imported.path("tools")) {
            assertThat(tool.path("enabled").asBoolean()).isTrue();
            String name = tool.path("name").asText();
            var stored = core.localCatalog().findToolByName(name).orElseThrow();
            assertThat(stored.visibility()).isEqualTo(Visibility.PUBLIC);
            assertThat(tool.path("id").asText()).isEqualTo(stored.id());
            ids.put(name, tool.path("id").asText());
        }
        assertThat(ids).containsOnlyKeys(READ, WRITE);
        assertThat(ids.get(READ)).isNotBlank().isNotEqualTo(ids.get(WRITE));
        return ids;
    }

    private static void assertReaderScope(NettyHttp1TestServer http, String token, String readerPath, String writerPath)
            throws Exception {
        for (String name : List.of(WRITE, "CHECK_INVENTORY")) {
            var denied = response(mcp(http, readerPath, token, name), 200);
            assertThat(denied.has("result")).isFalse();
            assertThat(denied.at("/error/code").asInt()).isEqualTo(-32602);
            assertThat(denied.at("/error/message").asText()).isEqualTo("Unknown tool: " + name);
        }
        var mismatch = response(mcp(http, readerPath, token, WRITE, READ), 400);
        assertThat(mismatch.at("/error/code").asInt()).isEqualTo(-32020);
        var duplicate = response(mcp(http, readerPath, token, READ, READ, WRITE), 400);
        assertThat(duplicate.at("/error/code").asInt()).isEqualTo(-32020);
        for (String name : new String[] {null, WRITE}) {
            assertThat(response(mcp(http, "/mcp", token, name), 403)
                            .path("detail")
                            .asText())
                    .contains("restricted to authorized Virtual Server endpoints");
            assertThat(response(mcp(http, writerPath, token, name), 404)
                            .path("detail")
                            .asText())
                    .isEqualTo("Server not found");
        }
    }

    private static String server(NettyHttp1TestServer http, String admin, String name, String tool) throws Exception {
        var body = Map.of("name", name, "visibility", "public", "associated_tools", List.of(tool));
        return response(http.post("/servers", admin, JSON.writeValueAsString(body)), 201)
                .path("id")
                .asText();
    }

    private static String issueReader(NettyHttp1TestServer http, String admin, String server) throws Exception {
        var body = Map.of(
                "name",
                "inventory-agent",
                "kind",
                "agent",
                "servers",
                List.of(server),
                "permissions",
                List.of("servers.use", "tools.read", "tools.execute"));
        var workload = response(http.post("/workloads", admin, JSON.writeValueAsString(body)), 201);
        assertThat(workload.path("all_servers")).isEqualTo(JSON.valueToTree(false));
        assertThat(workload.path("servers")).isEqualTo(JSON.valueToTree(List.of(server)));
        String path = "/workloads/" + workload.path("id").asText() + "/credentials/issue-versioned";
        var issue = Map.of("name", "reader", "ttl_seconds", 3600, "expected_version", workload.get("version"));
        return response(http.post(path, admin, JSON.writeValueAsString(issue)), 201)
                .path("token")
                .asText();
    }

    @Test
    void discoverySurvivesSnapshotReplacementWhilePublishingTheReader() throws Exception {
        var router = new Router();
        var attempts = new AtomicInteger();
        var methods = new ConcurrentLinkedQueue<String>();
        router.configureMcpHttpSnapshot((request, rejected) -> {
            methods.add(request.header("mcp-method"));
            return switch (attempts.incrementAndGet()) {
                case 1 -> throw new Router.McpHttpAuthenticationRejected();
                case 2 -> throw new SnapshotUnavailableException();
                default -> null;
            };
        });
        String path = "/servers/inventory-reader/mcp";
        router.post(
                path, request -> GatewayResponse.json(200, "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"tools\":[]}}"));
        try (var http = new NettyHttp1TestServer(router)) {
            assertThat(awaitReader(http, path, "reader").path("tools").isArray())
                    .isTrue();
            assertThat(methods).containsExactly("tools/list", "tools/list", "tools/list");
        }
    }

    private static JsonNode awaitReader(NettyHttp1TestServer http, String path, String token) throws Exception {
        // A refresh can publish the new credential during discovery. Never replay a tools/call.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        var listing = mcp(http, path, token, null);
        while (System.nanoTime() < deadline && awaitingPublication(listing.statusCode(), listing.body())) {
            Thread.sleep(50);
            listing = mcp(http, path, token, null);
        }
        if (listing.statusCode() == 503)
            throw new AssertionError("Inventory discovery " + path + " returned 503: "
                    + (awaitingPublication(503, listing.body())
                            ? "snapshot still unavailable at deadline"
                            : "unexpected response"));
        return response(listing, 200).path("result");
    }

    private static boolean awaitingPublication(int status, String body) {
        return status == 401 || (status == 503 && "{\"detail\":\"Data-plane snapshot unavailable\"}".equals(body));
    }

    @Test
    void otherDiscoveryErrorsAreNotPublicationSignals() {
        assertThat(awaitingPublication(503, "{\"detail\":\"Upstream unavailable\"}"))
                .isFalse();
        assertThat(awaitingPublication(403, "{\"detail\":\"Data-plane snapshot unavailable\"}"))
                .isFalse();
    }

    private static HttpResponse<String> mcp(
            NettyHttp1TestServer http, String path, String token, String name, String... nameHeaders) throws Exception {
        String method = name == null ? "tools/list" : "tools/call";
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 3).put("method", method);
        var params = body.putObject("params");
        params.putObject("_meta")
                .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var headers = new HashMap<String, List<String>>();
        headers.put("Accept", List.of("application/json, text/event-stream"));
        headers.put("Mcp-Protocol-Version", List.of("2026-07-28"));
        headers.put("Mcp-Method", List.of(method));
        if (name != null) {
            params.put("name", name).putObject("arguments");
            headers.put("Mcp-Name", nameHeaders.length == 0 ? List.of(name) : List.of(nameHeaders));
        }
        return http.post(path, token, body.toString(), headers);
    }

    private static JsonNode response(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.uri().getPath()).isEqualTo(status);
        var body = JSON.readTree(response.body());
        if (status == 200) {
            assertThat(body.path("jsonrpc").asText()).isEqualTo("2.0");
            assertThat(body.path("id").asInt()).isEqualTo(3);
            assertThat(body.has("error")).isNotEqualTo(body.has("result"));
        }
        return body;
    }

    private static void assertStock(HttpResponse<String> response, int writes) {
        var result = response(response, 200).path("result");
        assertThat(result.path("isError")).isEqualTo(JSON.valueToTree(false));
        assertThat(result.path("structuredContent"))
                .isEqualTo(JSON.valueToTree(Map.of("item", "notebook", "available", 12 - writes, "writes", writes)));
    }

    private static String inventorySpec(int port, String read, String write) {
        var body = JSON.createObjectNode().put("visibility", "public");
        var spec = body.putObject("spec").put("openapi", "3.0.3");
        spec.putObject("info").put("title", "Notebook inventory").put("version", "1");
        spec.putArray("servers").addObject().put("url", "http://127.0.0.1:" + port);
        var path = spec.putObject("paths").putObject("/inventory");
        Map.of("get", read, "post", write).forEach((method, name) -> {
            var operation = path.putObject(method).put("operationId", name);
            var success = operation.putObject("responses").putObject("200").put("description", "Notebook inventory");
            var schema =
                    success.putObject("content").putObject("application/json").putObject("schema");
            var properties = schema.put("type", "object").putObject("properties");
            properties.putObject("item").put("type", "string");
            properties.putObject("available").put("type", "integer");
            properties.putObject("writes").put("type", "integer");
        });
        return body.toString();
    }

    private static CleverConfig config() throws Exception {
        var defaults = CleverConfig.fromSystem();
        var fields = CleverConfig.class.getRecordComponents();
        var types = new Class<?>[fields.length];
        var values = new Object[fields.length];
        for (int i = 0; i < fields.length; i++) {
            types[i] = fields[i].getType();
            values[i] = switch (fields[i].getName()) {
                case "databaseUrl" ->
                    "jdbc:h2:mem:inventory-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
                case "storageBackend" -> "jdbc";
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "authRequired" -> true;
                case "jwtSecret" -> Optional.of("inventory-jwt-test-secret-with-at-least-32-bytes");
                case "encryptionKey" -> Optional.of(Base64.getEncoder().encodeToString(new byte[32]));
                case "bootstrapAdminUsername",
                        "bootstrapAdminEmail",
                        "bootstrapAdminPassword",
                        "managementBootstrapToken" -> Optional.empty();
                case "upstreamAllowedPrivateHosts" -> Set.of("127.0.0.1");
                case "upstreamAllowPrivateNetworks" -> false;
                default -> fields[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
