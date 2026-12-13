package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmQuotaPolicyTest {
    @Test
    void memberFilterRequiresTheExactVerifiedOwnerAndAllOtherSelectors() {
        var member = "User_" + "a".repeat(31);
        var template =
                """
                {"name":"owner","match":{"member_id":%s,"caller_id":"key"},"window":"day","max_requests":1}
                """;
        var rule = LlmQuotaPolicy.fromJson(template.formatted("\"" + member + "\""));
        var attempt = model("team", member, null, "east", Map.of());
        assertThat(rule.bucket("key", attempt, Instant.EPOCH)).isEqualTo("team");
        assertThat(rule.bucket("other", attempt, Instant.EPOCH)).isNull();
        for (String other : new String[] {null, "user_" + "a".repeat(31), "key"}) {
            assertThat(rule.bucket("key", model("team", other, null, "east", Map.of()), Instant.EPOCH))
                    .isNull();
        }
        assertThat(rule.targetOnly()).isFalse();
        assertThat(rule.toJson().path("match").path("member_id").textValue()).isEqualTo(member);
        assertThat(LlmQuotaPolicy.fromJson(rule.toJson().toString())).isEqualTo(rule);
        assertThat(grouped("[]").toJson().path("match").has("member_id")).isFalse();
        for (String invalid : List.of("null", "12", "false", "[]", "\"\"", "\"a b\"", "\"" + member + "x\"")) {
            assertThatThrownBy(() -> LlmQuotaPolicy.fromJson(template.formatted(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void localAdmissionDefersOnlyMatchingMemberChargesAndSharesTheLimitAcrossTokens() {
        var quota = new LlmLocalQuotaAdmission();
        var rule = new LlmQuotaPolicy(
                "rule",
                2,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"member","match":{"member_id":"owner"},"window":"minute","max_requests":1}
                """));
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(rule)), Map.of());
        var unbound = model("team", null, null, "east", Map.of());
        var first = new LlmUsageStore.Key("first", 1);
        assertThat(quota.begin(snapshot, first, "owner", unbound, 61000, 1000, true)
                        .rates())
                .isEmpty();
        quota.finish(first, null);
        var owner = model("team", "owner", null, "east", Map.of());
        var second = new LlmUsageStore.Key("second", 1);
        assertThat(quota.begin(snapshot, second, "key-a", owner, 61001, 1000, true)
                        .rates())
                .containsExactly(
                        new JdbcLlmQuotaSnapshot.DeferredRate("rule", 2, "team", LlmQuotaPolicy.Window.MINUTE, 1));
        quota.finish(second, null);
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("third", 1), "key-b", owner, 61002, 1000, true))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
    }

    @Test
    void groupsByCanonicalTrustedDimensionsAndKeepsExistingSingleKeys() {
        var attempt = model("team", "owner", "account", "east", Map.of("zone", "北:一"));
        assertThat(grouped("[]").bucket("a", attempt, Instant.EPOCH)).isEqualTo("team");
        assertThat(grouped("\"team\"").bucket("a", attempt, Instant.EPOCH)).isEqualTo("team");
        assertThat(grouped("[\"api_key\"]").bucket("a", attempt, Instant.EPOCH)).isEqualTo("a");
        assertThat(grouped("\"caller\"").toJson().get("group_by").textValue()).isEqualTo("caller");

        var rule = grouped("[\"tag:zone\",\"provider_key\",\"model\",\"member\",\"provider\",\"api_key\"]");
        assertThat(rule)
                .isEqualTo(grouped("[\"caller\",\"model\",\"member\",\"provider\",\"provider_key\",\"tag:zone\"]"));
        assertThat(LlmQuotaPolicy.fromJson(rule.toJson().toString())).isEqualTo(rule);
        String bucket = rule.bucket("a", attempt, Instant.EPOCH);
        assertThat(bucket).matches("[0-9a-f]{64}");
        assertThat(rule.bucket("b", attempt, Instant.EPOCH)).isNotEqualTo(bucket);
        assertThat(rule.bucket("a", model("team", "owner", "account", "west", Map.of("zone", "北:一")), Instant.EPOCH))
                .isEqualTo(bucket);
        for (var other : List.of(
                model("team2", "owner", "account", "east", Map.of("zone", "北:一")),
                model("team", "other", "account", "east", Map.of("zone", "北:一")),
                model("team", "owner", "backup", "east", Map.of("zone", "北:一")),
                model("team", "owner", "account", "east", Map.of()))) {
            assertThat(rule.bucket("a", other, Instant.EPOCH)).isNotNull().isNotEqualTo(bucket);
        }
        assertThat(rule.bucket("a", model("team", null, "account", "east", Map.of()), Instant.EPOCH))
                .isNull();
        assertThat(rule.bucket("a", model("team", "owner", null, "east", Map.of()), Instant.EPOCH))
                .isNull();
        assertThat(grouped("[\"caller\",\"tag:missing\"]").bucket("a", attempt, Instant.EPOCH))
                .isNull();
    }

    @Test
    void validatesTheEntireDimensionListBeforeAcceptingAnyPart() {
        assertThatThrownBy(() -> new LlmQuotaPolicy.Group(java.util.Collections.nCopies(9, "caller")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmQuotaPolicy.Group(java.util.Arrays.asList("member", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(grouped("\"provider_key\"").targetOnly()).isTrue();
        assertThat(grouped("\"member\"").targetOnly()).isFalse();
        String maxKey = "t".repeat(63);
        var max = grouped("[\"team\",\"model\",\"member\",\"caller\",\"provider\",\"provider_key\",\"tag:zone\",\"tag:"
                + maxKey + "\"]");
        var model = model("team", "owner", "account", "east", Map.of(maxKey, "界".repeat(128)));
        assertThat(max.bucket("a", model, Instant.EPOCH)).hasSize(64);
        for (var invalid : List.of(
                "null",
                "false",
                "0",
                "{}",
                "[true]",
                "[{}]",
                "[null]",
                "[[]]",
                "\"unknown\"",
                "\"tag:\"",
                "\"tag:Zone\"",
                "\"tag:" + maxKey + "a\"",
                "[\"caller\",\"api_key\"]",
                "[\"model\",\"model\"]",
                "[\"member\",\"unknown\"]",
                "[\"tag:a\",\"tag:a\"]",
                "[\"tag:a\",\"tag:b\",\"tag:c\",\"tag:d\",\"tag:e\",\"tag:f\",\"tag:g\",\"tag:h\",\"tag:i\"]")) {
            assertThatThrownBy(() -> grouped(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static LlmRegistry.Model model(
            String team, String owner, String account, String zone, Map<String, String> tags) {
        return new LlmRegistry.Model(
                "model",
                team,
                "chat",
                "provider",
                "native",
                true,
                0,
                LlmRegistry.Capability.CHAT,
                null,
                null,
                Map.of("zone", zone),
                account,
                tags,
                owner);
    }

    private static LlmQuotaPolicy.Definition grouped(String group) {
        return LlmQuotaPolicy.fromJson(
                """
                {"name":"grouped","window":"day","max_requests":1,"group_by":%s}
                """
                        .formatted(group));
    }

    @Test
    void fixedWindowsUseUtcEpochAndCeilRetryAfter() {
        var midnight = Instant.parse("2026-12-02T00:00:00Z").toEpochMilli();
        for (var window : LlmQuotaPolicy.Window.values()) {
            assertThat(window.slot(midnight)).isEqualTo(window.slot(midnight - 1) + 1);
            assertThat(window.retryAfter(midnight - 1)).isEqualTo(1);
        }
        assertThat(LlmQuotaPolicy.Window.HOUR.retryAfter(midnight)).isEqualTo(3600);
        assertThat(LlmQuotaPolicy.Window.DAY.retryAfter(midnight)).isEqualTo(86400);
    }

    @Test
    void overnightUsesStartDateAndDaylightSavingUsesLocalClock() {
        var policy = parse(
                """
                {"timezone":"Asia/Shanghai","dates":["2026-12-01"],"start_time":"22:00","end_time":"09:00"},
                {"timezone":"America/New_York","days_of_week":["sun"],"start_time":"01:15","end_time":"01:45"}
                """);
        assertThat(active(policy, "2026-12-01T13:59:59Z")).isTrue();
        assertThat(active(policy, "2026-12-01T14:00:00Z")).isFalse();
        assertThat(active(policy, "2026-12-02T00:59:59Z")).isFalse();
        assertThat(active(policy, "2026-12-02T01:00:00Z")).isTrue();
        // The repeated local hour is suspended in both offsets.
        assertThat(active(policy, "2026-11-01T05:30:00Z")).isFalse();
        assertThat(active(policy, "2026-11-01T06:30:00Z")).isFalse();
        assertThat(active(policy, "2026-11-01T06:45:00Z")).isTrue();
        assertThat(LlmQuotaPolicy.fromJson(policy.toJson().toString())).isEqualTo(policy);
        var gap = parse(
                """
                {"timezone":"America/New_York","days_of_week":["sun"],"start_time":"02:00","end_time":"03:00"}
                """);
        assertThat(active(gap, "2026-03-08T06:59:59Z")).isTrue();
        assertThat(active(gap, "2026-03-08T07:00:00Z")).isTrue();
    }

    @Test
    void rejectsAmbiguousOrInvalidSchedules() {
        for (var window : new String[] {
            """
                {"timezone":"UTC","dates":["2026-12-01"],"days_of_week":["tue"],"start_time":"22:00","end_time":"09:00"}
                """,
            """
                {"timezone":"+08:00","days_of_week":["tue"],"start_time":"22:00","end_time":"09:00"}
                """,
            """
                {"timezone":"UTC","days_of_week":["tue"],"start_time":"24:00","end_time":"09:00"}
                """,
            """
                {"timezone":"UTC","days_of_week":["tue","tue"],"start_time":"09:00","end_time":"24:00"}
                """,
            """
                {"timezone":"UTC","dates":["+12345-12-01"],"start_time":"09:00","end_time":"24:00"}
                """
        }) {
            assertThatThrownBy(() -> parse(window)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static LlmQuotaPolicy.Definition parse(String schedules) {
        return LlmQuotaPolicy.fromJson(
                """
                {"name":"weekly","window":"hour","max_requests":3,"schedules":[%s]}
                """
                        .formatted(schedules));
    }

    private static boolean active(LlmQuotaPolicy.Definition definition, String instant) {
        return definition.active(Instant.parse(instant));
    }
}
