package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.*;

class LlmHealthPolicyTest {
    @Test
    void passiveRulesAreOptionalBoundedAndStoredOutsideTheLegacyHealthColumn() {
        var passive = JSON.readTree(
                """
                {"failure_threshold":1,"cooldown_ms":1200,"trigger_statuses":[401,408,409,425,429,500,599],
                 "trigger_on_transport":false,"trigger_on_timeout":false,"max_retry_after_ms":600000}
                """);
        var policy = LlmHealthPolicy.parse(passive, null);
        assertThat(policy.toJson()).isEqualTo(passive);
        assertThat(policy.toStorage()).isEqualTo(new LlmHealthPolicy(1, 1200).toStorage());
        var stored = LlmRoutingOptions.DEFAULT.toStorage(policy);
        assertThat(JSON.readTree(stored).path("cooldown_options").size()).isEqualTo(4);
        assertThat(LlmHealthPolicy.fromStorage(policy.toStorage(), stored)).isEqualTo(policy);
        assertThat(LlmRoutingOptions.fromStorage(stored)).isEqualTo(LlmRoutingOptions.DEFAULT);
        assertThat(LlmHealthPolicy.fromStorage(null, stored)).isNull();
        assertThat(LlmHealthPolicy.parse(JSON.createObjectNode(), policy)).isEqualTo(policy);
        var changed = LlmHealthPolicy.parse(
                JSON.readTree("""
                {"trigger_statuses":[],"max_retry_after_ms":250}
                """),
                policy);
        assertThat(changed.toJson().path("trigger_statuses").size()).isZero();
        assertThat(changed.toJson().path("trigger_on_timeout").booleanValue()).isFalse();
        assertThat(LlmHealthPolicy.fromStorage(changed.toStorage(), LlmRoutingOptions.DEFAULT.toStorage(changed)))
                .isEqualTo(changed);
        var reset = LlmHealthPolicy.parse(
                JSON.readTree(
                        """
                {"trigger_statuses":null,"trigger_on_timeout":true,"trigger_on_transport":true,"max_retry_after_ms":0}
                """),
                changed);
        assertThat(reset).isEqualTo(new LlmHealthPolicy(1, 1200));
        assertThat(LlmRoutingOptions.DEFAULT.toStorage(reset)).isNull();
        assertThat(reset.toJson().size()).isEqualTo(2);
        var both = update("{\"ignore_statuses\":[],\"prompt\":\"ping\"}", policy);
        var routing = LlmRoutingOptions.DEFAULT.toStorage(both);
        assertThat(LlmHealthPolicy.fromStorage(both.toStorage(), routing)).isEqualTo(both);
        assertThat(LlmHealthPolicy.fromStorage(policy.toStorage(), routing)).isEqualTo(policy);
        assertThat(update("null", both)).isEqualTo(policy);
        for (var invalid : List.of(
                "true", "null", "[]", "{\"cooldown_ms\":3000}", "{\"background_check\":{}}", "{\"unknown\":1}")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() ->
                            LlmHealthPolicy.fromStorage(policy.toStorage(), "{\"cooldown_options\":" + invalid + "}"));
        }
    }

    @Test
    void cooldownRulesRejectUnsupportedCodesAndUnboundedValues() {
        var capped = new LlmHealthPolicy(2, 750, null, new LlmHealthPolicy.Cooldown(null, true, true, 3000));
        assertThat(capped.cooldownMillis(1)).isEqualTo(250);
        assertThat(capped.cooldownMillis(-1)).isEqualTo(750);
        assertThat(capped.cooldownMillis(Long.MAX_VALUE)).isEqualTo(3000);
        assertThat(capped.cooldown().counts(600)).isFalse();
        assertThat(capped.cooldown().counts(408)).isTrue();
        var source = new java.util.ArrayList<>(List.of(429));
        var options = new LlmHealthPolicy.Cooldown(source, true, true, 0);
        source.add(500);
        assertThat(options.triggerStatuses()).containsExactly(429);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmHealthPolicy.Cooldown(
                        java.util.stream.IntStream.range(500, 517).boxed().toList(), true, true, 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> LlmHealthPolicy.parse(JSON.readTree("{\"stop\":true}"), null));
        assertThatIllegalArgumentException().isThrownBy(() -> LlmHealthPolicy.parse(JSON.readTree("[]"), null));
        for (var bad : List.of(
                "false",
                "[null]",
                "[429,429]",
                "[\"429\"]",
                "[429.0]",
                "[200]",
                "[302]",
                "[400]",
                "[403]",
                "[422]",
                "[499]",
                "[600]",
                "[4294967725]",
                "[500,501,502,503,504,505,506,507,508,509,510,511,512,513,514,515,516]")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmHealthPolicy.parse(JSON.readTree("{\"trigger_statuses\":" + bad + "}"), null));
        }
        for (var bad : List.of("1", "0", "null", "\"true\"", "{}")) {
            for (var name : List.of("trigger_on_timeout", "trigger_on_transport")) {
                assertThatIllegalArgumentException()
                        .isThrownBy(() -> LlmHealthPolicy.parse(JSON.readTree("{\"" + name + "\":" + bad + "}"), null));
            }
        }
        for (var bad : List.of("-1", "1", "249", "600001", "\"500\"", "1.5", "4294967725", "null")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(
                            () -> LlmHealthPolicy.parse(JSON.readTree("{\"max_retry_after_ms\":" + bad + "}"), null));
        }
    }

    private static LlmHealthPolicy update(String check, LlmHealthPolicy current) {
        return LlmHealthPolicy.parse(JSON.readTree("{\"background_check\":" + check + "}"), current);
    }

    @Test
    void optInProbeOptionsRoundTripAndCanBeClearedWithoutDisablingPassiveHealth() {
        var old = LlmHealthPolicy.fromStorage(
                """
                {"failure_threshold":2,"cooldown_ms":250,"background_check":{"interval_seconds":10,"timeout_seconds":3}}
                """);
        assertThat(old).isEqualTo(new LlmHealthPolicy(2, 250, new LlmHealthPolicy.Background(10, 3)));
        assertThat(old.toJson().path("background_check").size()).isEqualTo(2);
        var custom = update(
                """
                {"prompt":"ping","max_tokens":1,"ignore_statuses":[300,599],"stale_after_seconds":1}
                """,
                old);
        assertThat(custom.toJson().path("background_check"))
                .isEqualTo(
                        JSON.readTree(
                                """
                {"prompt":"ping","max_tokens":1,"ignore_statuses":[300,599],"stale_after_seconds":1,
                 "interval_seconds":10,"timeout_seconds":3}
                """));
        assertThat(update("{}", custom)).isEqualTo(custom);
        assertThat(LlmHealthPolicy.parse(custom.toJson(), null)).isEqualTo(custom);
        var changed = update(
                """
                {"prompt":"Respond with OK","max_tokens":32,"ignore_statuses":[],"stale_after_seconds":10800}
                """,
                custom);
        assertThat(changed.toJson().at("/background_check/ignore_statuses").size())
                .isZero();
        assertThat(changed.toJson().at("/background_check/max_tokens").intValue())
                .isEqualTo(32);
        assertThat(update(
                        """
                {"prompt":null,"max_tokens":null,"ignore_statuses":null,"stale_after_seconds":null}
                """,
                        changed))
                .isEqualTo(old);
        assertThat(update("null", changed)).isEqualTo(new LlmHealthPolicy(2, 250));
        assertThat(update("{}", null)).isEqualTo(new LlmHealthPolicy(3, 30000, new LlmHealthPolicy.Background(60, 3)));
    }

    @Test
    void ignoresAreImmutableAndOmittedExpiryFollowsIntervalChanges() {
        var statuses = new java.util.ArrayList<>(List.of(409));
        var check = new LlmHealthPolicy.Background(8, 2, "ping", 4, statuses, null);
        statuses.add(503);
        assertThat(check.ignoreStatuses()).containsExactly(409);
        assertThat(check.staleAfterMillis()).isEqualTo(24000);
        var revised = update("{\"interval_seconds\":9}", new LlmHealthPolicy(1, 250, check));
        assertThat(revised.background().staleAfterMillis()).isEqualTo(27000);
        assertThat(revised.background().ignoreStatuses()).containsExactly(409);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmHealthPolicy.Background(
                        5,
                        3,
                        "ping",
                        1,
                        java.util.stream.IntStream.range(400, 417).boxed().toList(),
                        null));
    }

    @Test
    void persistedOverridesCannotEnableProbesOrChangeTheSchedulerTiming() {
        var old = update("{}", null);
        var custom = update("{\"max_tokens\":12,\"stale_after_seconds\":21}", old);
        var routing = LlmRoutingOptions.DEFAULT.toStorage(custom);
        assertThat(LlmRoutingOptions.DEFAULT.toStorage(old)).isNull();
        assertThat(custom.toStorage()).isEqualTo(old.toStorage());
        assertThat(LlmHealthPolicy.fromStorage(custom.toStorage(), routing)).isEqualTo(custom);
        assertThat(LlmHealthPolicy.fromStorage(old.toStorage(), "{\"targets\":{}}"))
                .isEqualTo(old);
        assertThat(LlmHealthPolicy.fromStorage(null, routing)).isNull();
        assertThat(LlmHealthPolicy.fromStorage(LlmHealthPolicy.DEFAULT.toStorage(), routing))
                .isEqualTo(LlmHealthPolicy.DEFAULT);
        for (var invalid : List.of(
                "false",
                "null",
                "{\"interval_seconds\":30}",
                "{\"timeout_seconds\":5}",
                "{\"prompt\":\"private-value\"}",
                "{\"unknown\":true}")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmHealthPolicy.fromStorage(
                            old.toStorage(), "{\"targets\":{},\"background_options\":" + invalid + "}"));
        }
    }

    @Test
    void rejectsArbitraryProbeContentInvalidLimitsAndAmbiguousStatuses() {
        for (var invalid : List.of(
                "[]",
                "{\"extra\":true}",
                "{\"prompt\":true}",
                "{\"prompt\":\"private-text\"}",
                "{\"prompt\":\"\"}",
                "{\"max_tokens\":0}",
                "{\"max_tokens\":33}",
                "{\"max_tokens\":\"8\"}",
                "{\"max_tokens\":1.25}",
                "{\"stale_after_seconds\":0}",
                "{\"stale_after_seconds\":10801}",
                "{\"stale_after_seconds\":2147483648}",
                "{\"ignore_statuses\":false}",
                "{\"ignore_statuses\":[\"429\"]}",
                "{\"ignore_statuses\":[429,429]}",
                "{\"ignore_statuses\":[200]}",
                "{\"ignore_statuses\":[600]}",
                "{\"ignore_statuses\":[null]}",
                "{\"ignore_statuses\":[429.1]}",
                "{\"ignore_statuses\":[4294967725]}",
                "{\"ignore_statuses\":[300,301,302,303,304,305,306,307,308,309,310,311,312,313,314,315,316]}")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> update(invalid, null))
                    .withMessageNotContaining("private-text");
        }
    }
}
