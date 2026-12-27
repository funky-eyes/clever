package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.LlmRegistry.RoutingStrategy.*;
import static icu.funkye.clever.llm.LlmRoutingOptions.DEFAULT;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.*;

class LlmRoutingOptionsTest {
    private static final String SOURCES =
            """
       [{"type":"header","name":"X-Tenant"},{"type":"cookie","name":"Session"},{"type":"client_ip"},{"type":"api_key"}]
       """;

    private static LlmRoutingOptions policy(String sources) {
        return LlmRoutingOptions.parse(JSON.readTree("{\"hash_on\":" + sources + "}"), DEFAULT, CONSISTENT_HASH);
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/v1/chat/completions", "", headers, new byte[0], null);
    }

    @Test
    void firstAvailableSourceUsesOnlyResolvedClientAddressAndAuthenticatedId() throws Exception {
        var p = policy(SOURCES);
        assertThat(p.hashOn().getFirst().name()).isEqualTo("x-tenant");
        var address = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        var headers = Map.of("X-Tenant", List.of(" a "), "Cookie", List.of("Session=1; Session=2"));
        assertThat(p.hashKey(request(headers), "caller", address)).isEqualTo(StableKeyHash.sha256("a"));
        assertThat(p.hashKey(
                        request(Map.of(
                                "X-Tenant", List.of(" "), "Cookie", List.of("other=y; session=z; bad", "Session=1=="))),
                        "caller",
                        address))
                .isEqualTo(StableKeyHash.sha256("1=="));
        var spoofed =
                request(Map.of("X-Forwarded-For", List.of("192.0.2.1"), "Authorization", List.of("Bearer secret")));
        assertThat(p.hashKey(spoofed, "caller", address)).isEqualTo(StableKeyHash.sha256("127.0.0.1"));
        assertThat(p.hashKey(spoofed, "caller", null)).isEqualTo(StableKeyHash.sha256("caller"));
        assertThat(p.hashKey(spoofed, "", null)).isEqualTo(StableKeyHash.sha256(""));
        assertThat(p.hashKey(request(Map.of("X-Tenant", List.of("a".repeat(512)))), null, null))
                .hasSize(64);
        assertThat(p.toStorage()).doesNotContain("secret", "caller");
    }

    @Test
    void cookieUsesExactNamesAndTrimsOnlyTheOutsideOfEachPair() {
        var p = policy(SOURCES);
        var headers = Map.of(
                "X-TENANT", List.of(" \t"),
                "CoOkIe",
                        List.of(
                                ";;Session;session=x;Session =y;SessionMore=z; =skip;;",
                                " \tSession=  key== \t;other=ignored,too;;"));
        assertThat(p.hashKey(request(headers), "caller", null)).isEqualTo(StableKeyHash.sha256("  key=="));
        assertThat(p.hashKey(request(Map.of("Cookie", List.of("Session=\t ;session=x"))), "caller", null))
                .isEqualTo(StableKeyHash.sha256("caller"));
        var max = "z".repeat(512);
        assertThat(p.hashKey(request(Map.of("Cookie", List.of("other=x;Session=" + max + " \t;"))), null, null))
                .isEqualTo(StableKeyHash.sha256(max));
    }

    @Test
    void checksOnlyTheFirstAvailableSourceInPolicyOrder() {
        var p = policy(
                """
            [{"type":"cookie","name":"sid"},{"type":"cookie","name":"SID"},{"type":"header","name":"X-Tenant"}]
            """);
        var cookies = List.of("SID=second;sid=first;SID=duplicate");
        var headers = Map.of("Cookie", cookies, "X-Tenant", List.of("duplicate", "duplicate"));
        assertThat(p.hashKey(request(headers), null, null)).isEqualTo(StableKeyHash.sha256("first"));
        assertThat(p.hashKey(request(Map.of("Cookie", List.of("sid=;SID=next"))), null, null))
                .isEqualTo(StableKeyHash.sha256("next"));
        assertThat(p.hashKey(request(Map.of()), "ignored", null)).isEqualTo(StableKeyHash.sha256(""));
    }

    @Test
    void rejectsAmbiguousAndUnboundedValuesWithoutReflectingThem() {
        var p = policy(SOURCES);
        for (var headers : List.of(
                Map.of("x-tenant", List.of("secret"), "X-TENANT", List.of("secret")),
                Map.of("cookie", List.of("Session=", "Session=secret")),
                Map.of("cookie", List.of("Session=secret; Session=\t")),
                Map.of("Cookie", List.of("Session="), "cOoKiE", List.of("  Session=")),
                Map.of("cookie", List.of("Session=\tsecret")),
                Map.of("cookie", List.of("Session=" + "a".repeat(513))),
                Map.of("cookie", List.of("Session=secret,x")),
                Map.of("cookie", List.of("Session=secret\n")),
                Map.of("x-tenant", List.of("secret\r")),
                Map.of("x-tenant", List.of("\u2002secret")),
                Map.of("x-tenant", List.of("secret" + "a".repeat(507))),
                Map.of("x-tenant", List.of("secret\0")),
                Map.of("x-tenant", List.of("secret\u00ff")))) {
            assertThatThrownBy(() -> p.hashKey(request(headers), "caller", null))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> {
                        assertThat(error.status).isEqualTo(400);
                        assertThat(error.type).isEqualTo("invalid_request_error");
                        assertThat(error.code).isEqualTo("invalid_request");
                        assertThat(error.param).isNull();
                    })
                    .hasMessage("Expected one bounded routing key.");
        }
    }

    @Test
    void validatesConfigAndRejectsMalformedStoredOverrides() {
        for (var invalid : List.of(
                "1",
                "[{}]",
                "[true]",
                "[{\"type\":1}]",
                "[{\"type\":\"other\"}]",
                "[{\"type\":\"header\"}]",
                "[{\"type\":\"header\",\"name\":\"Bad Name\"}]",
                "[{\"type\":\"header\",\"name\":\"AuThorization\"}]",
                "[{\"type\":\"cookie\",\"name\":null}]",
                "[{\"type\":\"api_key\",\"name\":\"unused\"}]",
                "[{\"type\":\"client_ip\",\"extra\":true}]",
                "[{\"type\":\"header\",\"name\":\"X\"},{\"type\":\"header\",\"name\":\"x\"}]",
                "[1,2,3,4,5,6,7,8,9]")) {
            assertThatIllegalArgumentException().isThrownBy(() -> policy(invalid));
        }
        assertThatIllegalArgumentException()
                .isThrownBy(() ->
                        LlmRoutingOptions.parse(JSON.readTree("{\"hash_on\":" + SOURCES + "}"), DEFAULT, FAILOVER));
        for (var value : List.of("[]", "{}", "{\"targets\":{\"p\":null}}", "{\"targets\":{\"a\":1,\"b\":1,\"c\":1}}"))
            assertThatIllegalArgumentException().isThrownBy(() -> LlmRoutingOptions.fromStorage(value));
        for (var invalid : List.of("-1", "6", "1.5", "true", "2147483648", "\"1\"")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmRoutingOptions.fromStorage("{\"targets\":{\"p\":" + invalid + "}}"));
            assertThatIllegalArgumentException()
                    .isThrownBy(() ->
                            LlmRoutingOptions.fromStorage("{\"targets\":{},\"primary_retries\":" + invalid + "}"));
        }
    }

    @Test
    void cyclicFallbackOrderIsOptInAndRetainedInStorage() {
        var saved = LlmRoutingOptions.fromStorage(
                """
            {"fallback_order":"cyclic","targets":{"b":1}}
            """);
        assertThat(JSON.readTree(saved.toStorage()).path("fallback_order").asText())
                .isEqualTo("cyclic");
        assertThat(saved.retain(List.of(new LlmRegistry.Target("b", "model-b"))))
                .isEqualTo(saved);
        assertThat(LlmRoutingOptions.fromStorage(saved.toStorage())).isEqualTo(saved);
        for (var reset : List.of("null", "\"registered\"")) {
            assertThat(LlmRoutingOptions.parse(JSON.readTree("{\"fallback_order\":" + reset + "}"), saved, ROUND_ROBIN))
                    .isEqualTo(DEFAULT);
        }
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> LlmRoutingOptions.fromStorage(
                                """
              {"targets":{},"hash_on":[{"type":"api_key"}],"fallback_order":"cyclic"}
              """));
        for (var previous : List.of("{}", "{\"fallback_order\":\"registered\"}", "{\"fallback_order\":null}")) {
            var json = (tools.jackson.databind.node.ObjectNode) JSON.readTree(previous);
            json.putObject("targets");
            assertThat(LlmRoutingOptions.fromStorage(json.toString())).isEqualTo(DEFAULT);
        }
        for (var invalid : List.of("true", "1", "\"CYCLIC\"", "[]", "{}")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(
                            () -> LlmRoutingOptions.fromStorage("{\"targets\":{},\"fallback_order\":" + invalid + "}"));
        }
    }

    @Test
    void preservesExistingSettingsByProviderAcrossReorderingAndDropsRemovedTargets() {
        assertThat(LlmRoutingOptions.fromStorage(null)).isEqualTo(DEFAULT);
        assertThat(DEFAULT.toStorage()).isNull();
        var settings = new LlmRoutingOptions(policy(SOURCES).hashOn(), 0, Map.of("a", 5, "b", 1));
        assertThat(LlmRoutingOptions.fromStorage(settings.toStorage())).isEqualTo(settings);
        var b = new LlmRegistry.Target("b", "model-b");
        assertThat(settings.retain(List.of(b, new LlmRegistry.Target("a", "model-a"))))
                .isEqualTo(settings);
        assertThat(settings.retain(List.of(b, new LlmRegistry.Target("c", "model-c"))))
                .isEqualTo(new LlmRoutingOptions(settings.hashOn(), 0, Map.of("b", 1)));
        assertThat(LlmRoutingOptions.parse(
                        JSON.readTree(
                                """
            {"targets":[{"provider_id":"b"},{"provider_id":"a"}]}
            """),
                        settings,
                        CONSISTENT_HASH))
                .isEqualTo(settings);
        var removed = LlmRoutingOptions.parse(
                JSON.readTree(
                        """
            {"primary_retries":null,"targets":[{"provider_id":"b","retries":null},{"provider_id":"c"}]}
            """),
                settings,
                FAILOVER);
        assertThat(removed).isEqualTo(DEFAULT);
        var first = route(0, "x");
        var backup = route(1, "a");
        assertThat(settings.retries(first)).isZero();
        assertThat(settings.retries(backup)).isEqualTo(5);
        assertThat(DEFAULT.retries(first)).isEqualTo(2);
        assertThat(DEFAULT.retries(backup)).isEqualTo(2);
    }

    private static LlmRegistry.Route route(int priority, String id) {
        return new LlmRegistry.Route(
                "t",
                "a",
                "m",
                1,
                id,
                1,
                "https://example.invalid",
                priority,
                "openai",
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                new LlmRetryPolicy(1, 2, 0, java.util.Set.of(429), 0));
    }
}
