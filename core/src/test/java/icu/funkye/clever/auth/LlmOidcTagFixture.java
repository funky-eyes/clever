package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;

import static icu.funkye.clever.auth.LlmOidcCallerContractTest.jwks;
import static icu.funkye.clever.auth.LlmOidcCallerContractTest.send;
import static icu.funkye.clever.auth.LlmOidcCallerContractTest.token;

/** Two approved issuers share the same key and caller but declare different cost labels. */
public final class LlmOidcTagFixture implements AutoCloseable {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String AUD = "usage-test";
    private final HttpServer server;
    private final KeyPair key;
    private final String origin;

    public LlmOidcTagFixture() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        key = generator.generateKeyPair();
        byte[] keys = jwks(key, "tag-key");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/jwks", ex -> send(ex, keys));
        for (String suffix : new String[] {"", "/partner"}) {
            var meta = JSON.writeValueAsBytes(
                    JSON.createObjectNode().put("issuer", origin + suffix).put("jwks_uri", origin + "/jwks"));
            server.createContext(suffix + "/.well-known/openid-configuration", ex -> send(ex, meta));
        }
        server.start();
    }

    public LlmOidcCallers policy(CleverConfig config, String team, String caller) {
        var profiles = JSON.createArrayNode();
        for (String suffix : new String[] {"", "/partner"}) {
            var issuer = profiles.addObject().put("issuer", origin + suffix).put("audience", AUD);
            var bindings = issuer.putArray("bindings");
            bindings.addObject()
                    .put("subject", "direct")
                    .put("caller_id", caller)
                    .put("team_id", team);
            bindings.addObject()
                    .put("subject", "other-team")
                    .put("caller_id", caller)
                    .put("team_id", "different");
            bindings.addObject()
                    .put("subject", "blocked")
                    .put("caller_id", caller)
                    .put("team_id", team)
                    .put("enabled", false);
            var mapping = issuer.putArray("claim_mappings").addObject().put("name", "reports");
            mapping.putArray("match")
                    .addObject()
                    .put("claim", "department")
                    .put("op", "exact")
                    .putArray("values")
                    .add("analytics");
            mapping.putObject("resolve").put("team_id", team).put("caller_id", caller);
            var tags = issuer.putObject("tag_claims")
                    .put("region", suffix.isEmpty() ? "business.region" : "partner_region")
                    .put("services", "cost_services")
                    .put("code", "https://id.example.test/department");
            for (int i = 0; i < 29; i++) tags.put("extra" + i, "billing.unit" + i);
        }
        return LlmOidcCallers.parse(
                profiles.toString(),
                config,
                (issuer, audience) -> new OidcAuthenticator(
                        issuer, audience, null, Duration.ofSeconds(4), ApacheHttpTestClients.bounded()));
    }

    public String sign(String issuerSuffix, String subject, ObjectNode claims) throws Exception {
        return token(
                key,
                "tag-key",
                origin + issuerSuffix,
                AUD,
                subject,
                Instant.now().getEpochSecond() + 3600,
                claims);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
