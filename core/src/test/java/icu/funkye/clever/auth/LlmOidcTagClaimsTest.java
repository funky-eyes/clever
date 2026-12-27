package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmOidcTagClaimsTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String PROFILE =
            """
        [{"issuer":"https://oidc.example.test","audience":"llm-api",
          "bindings":[{"subject":"analyst","team_id":"test-team","caller_id":"test-caller"}],
          "tag_claims":%s}]
        """;

    @Test
    void permitsBoundedIssuerMappingsIncludingLiteralAndNestedClaims() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            var entries = JSON.createObjectNode()
                    .put("region", "business.region")
                    .put("department", "https://id.example.test/cost-center")
                    .put("zone", "geo");
            for (int i = 3; i < 32; i++) entries.put("k" + i, "business.k" + i);
            assertThat(LlmOidcCallers.parse(PROFILE.formatted(entries), config, runtime))
                    .isNotNull();
            assertThat(LlmOidcCallers.parse(PROFILE.formatted("{}"), config, runtime))
                    .isNotNull();
            entries.put("too_many", "cost_code");
            assertThatThrownBy(() -> LlmOidcCallers.parse(PROFILE.formatted(entries), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasNoCause();
        }
    }

    @Test
    void rejectsNonScalarMappingsReservedTagsAndSensitiveClaimPathsWithoutEchoingValues() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            for (String invalid : List.of(
                    "false",
                    "null",
                    "[]",
                    "{\"region\":null}",
                    "{\"region\":42}",
                    "{\"region\":{}}",
                    "{\"region\":[]}",
                    "{\"region\":\"path\",\"region\":\"other\"}")) {
                assertInvalid(invalid, config, runtime);
            }
            for (String invalid : List.of(
                    "",
                    "Region",
                    "0",
                    "a:b",
                    "a-b",
                    "a".repeat(64),
                    "team_id",
                    "caller_id",
                    "scope",
                    "roles",
                    "issuer",
                    "token",
                    "username",
                    "api_key",
                    "user_id",
                    "authorization",
                    "credential",
                    "email")) {
                assertInvalid(
                        JSON.createObjectNode()
                                .put(invalid, "classification.sentinel")
                                .toString(),
                        config,
                        runtime);
            }
            for (String path : List.of(
                    "",
                    " ",
                    "business..unit",
                    "a.",
                    "a.b[*]",
                    "/private",
                    " business.region",
                    "entry\nregion",
                    "profile.*",
                    "x".repeat(513),
                    "sub",
                    "iss",
                    "aud",
                    "jti",
                    "exp",
                    "nbf",
                    "iat",
                    "azp",
                    "nonce",
                    "email",
                    "email_verified",
                    "custom.Preferred_Username",
                    "a.b.PASSWORD",
                    "claims.clientSecret",
                    "old.api-key",
                    "https://id.example.test/refresh_token",
                    "business.AccessToken",
                    "service.private_key",
                    "caller_id",
                    "userId",
                    "team_id",
                    "header.authorization",
                    "token",
                    "name",
                    "phone_number",
                    "credentials")) {
                assertInvalid(JSON.createObjectNode().put("region", path).toString(), config, runtime);
            }
        }
    }

    private static void assertInvalid(String mapping, CleverConfig config, ApacheHttpRuntime runtime) {
        assertThatThrownBy(() -> LlmOidcCallers.parse(PROFILE.formatted(mapping), config, runtime))
                .as("reject %s", mapping)
                .isInstanceOf(IllegalArgumentException.class)
                .hasNoCause()
                .hasMessageContaining("CLEVER_LLM_OIDC_ISSUERS")
                .hasMessageNotContaining("classification.sentinel");
    }

    @Test
    void refusesNonFiniteNumericClaims() {
        var only = LlmOidcTagClaims.parse(JSON.createObjectNode().put("region", "region"));
        assertThat(only.select(JSON.readTree("{\"region\":1e999}"))).isEmpty();
        assertThat(only.select(JSON.readTree("{\"region\":[1,-1e999]}"))).isEmpty();
    }

    @Test
    void rejectsNestedPrivateFields() {
        for (String path : List.of(
                "internal.session_token",
                "external.role",
                "custom.subject",
                "local.user_name",
                "entitlements",
                "role_id",
                "https://user:password@example.test/claims/unit",
                "local.permission",
                "address.postal_code",
                "https://example.test/claims/token",
                "managed.access_key_id")) {
            assertThatThrownBy(
                            () -> LlmOidcTagClaims.parse(JSON.createObjectNode().put("region", path)), path)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void literalKeysWinAndArraysRequireEveryValueToBeValid() {
        var selector = LlmOidcTagClaims.parse(JSON.createObjectNode()
                .put("region", "business.region")
                .put("service", "cost_services")
                .put("tier", "tier")
                .put("dept", "https://id.example.test/department"));
        var data = JSON.createObjectNode().put("tier", 4).put("https://id.example.test/department", "研发");
        data.putObject("business").put("region", "nested");
        data.putArray("cost_services")
                .add("写真")
                .add(27)
                .add("27")
                .add("💬")
                .add("中")
                .add("\uE000");
        assertThat(selector.select(data))
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("region", "nested", "service", "27,中,写真,\uE000,💬", "tier", "4", "dept", "研发"));
        data.put("business.region", "literal");
        assertThat(selector.select(data)).containsEntry("region", "literal");
        data.putNull("business.region");
        assertThat(selector.select(data)).doesNotContainKey("region");
        var only = LlmOidcTagClaims.parse(JSON.createObjectNode().put("region", "region"));
        assertThat(only.select(JSON.createObjectNode().put("region", "💬".repeat(128))))
                .containsEntry("region", "💬".repeat(128));
        for (String invalid : List.of(
                "{}",
                "true",
                "null",
                "[]",
                "[1,null]",
                "[\"ok\",true]",
                "[[1]]",
                "[1,{}]",
                "[\"east\",\" west\"]",
                "[\"a\",\"" + "x".repeat(127) + "\"]")) {
            var value = JSON.createObjectNode();
            value.set("region", JSON.readTree(invalid));
            assertThat(only.select(value)).isEmpty();
        }
        for (String invalid : List.of(
                "",
                " e",
                "e ",
                "\u00a0east",
                "east\u3000",
                "a\nb",
                "a\u0000b",
                "\ud800",
                "💬".repeat(129),
                "Bearer private-value",
                "Basic fixture",
                "eyJabc.fixture.token",
                "-----BEGIN CERTIFICATE-----",
                "person@example.test")) {
            assertThat(only.select(JSON.createObjectNode().put("region", invalid)))
                    .isEmpty();
        }
        assertThat(selector.select(JSON.createObjectNode())).isEmpty();
        assertThat(LlmOidcTagClaims.parse(null).select(data)).isEmpty();
    }
}
