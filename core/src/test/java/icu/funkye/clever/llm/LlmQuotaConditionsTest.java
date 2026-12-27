package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmQuotaConditionsTest {
    private static final LlmRegistry.Model BARE =
            new LlmRegistry.Model("id", "team", "Chat-4", "primary", "native", true, 0);
    private static final LlmRegistry.Model SELECTED = new LlmRegistry.Model(
                    "id",
                    "team",
                    "Chat-4",
                    "primary",
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT,
                    null,
                    null,
                    Map.of("region", "provider"),
                    "key",
                    Map.of("region", "account"),
                    "owner")
            .withBudgetTags(
                    new LlmBudgetTags(Map.of("region", "east"), Map.of("tier", "silver"), Map.of("tier", "gold")));
    private static final String NAME =
            """
            {"dimension":"model_name","operator":"~*","value":"^chat-[0-9]+$"}""";
    private static final String MISSING =
            """
            {"dimension":"member","operator":"~=","negate":true,"value":"owner"}""";

    @Test
    void validatesExactIdentifiersBeforeAnyScopeQuery() {
        assertThat(leaf("team", "==", LlmRegistry.PLATFORM).conditions().references())
                .containsExactly(new LlmQuotaConditions.Reference("team", LlmRegistry.PLATFORM));
        for (var key : List.of("member", "team", "caller", "api_key", "model", "provider")) {
            int limit = key.equals("caller") || key.equals("api_key") ? 64 : 36;
            assertThat(leaf(key, "~=", "a".repeat(limit))).isNotNull();
            for (var bad : List.of("a".repeat(limit + 1), " leading", "trailing ", "a/b", "a\\u0000b")) {
                assertThatThrownBy(() -> leaf(key, "==", bad)).as(key).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> conditions(
                                """
                    {"dimension":"%s","operator":"in","value":["good","%s"]}"""
                                        .formatted(key, bad)))
                        .as(key)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void matchingAndJsonStayImmutableAcrossSnapshotReloadsAndCallerMutations() {
        var input = conditions(NAME).toJson();
        var rule = LlmQuotaPolicy.parse(input);
        var reload = LlmQuotaPolicy.fromJson(rule.toJson().toString());
        var output = rule.toJson();
        input.withArray("conditions").removeAll();
        output.withArray("conditions").removeAll();
        assertThat(rule.toJson().path("conditions").size()).isOne();
        assertThat(rule).isEqualTo(reload).hasSameHashCodeAs(reload);
        assertThat(rule).isNotEqualTo(conditions(MISSING));
        assertThat(rule.bucket("caller", BARE, Instant.EPOCH)).isEqualTo("team");
        var target = BARE.withBudgetTags(new LlmBudgetTags(Map.of(), Map.of(), Map.of("tier", "gold")));
        assertThat(leaf("model_tag:tier", "==", "gold").bucket("caller", target, Instant.EPOCH))
                .isEqualTo("team");
    }

    @Test
    void rejectsExcessiveCompiledPatternsTotalBytesReferencesAndNonText() {
        var list = """
             {"dimension":"%s","operator":"in","value":[%s]}""";
        var options = String.join(
                ",",
                java.util.stream.IntStream.range(0, 64)
                        .mapToObj(i -> "\"v" + i + "\"")
                        .toList());
        var first = list.formatted("member", options);
        var second = list.formatted("model", options);
        assertThat(conditions(first + "," + second).conditions().references()).hasSize(128);
        assertThatThrownBy(() -> conditions(first + "," + second + "," + list.formatted("api_key", options)))
                .isInstanceOf(IllegalArgumentException.class);
        var huge =
                list.formatted("model_name", String.join(",", Collections.nCopies(64, "\"" + "a".repeat(512) + "\"")));
        assertThatThrownBy(() -> conditions(huge + "," + huge)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leaf("model_name", "==", "a".repeat(513)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leaf("model_name", "==", "界".repeat(171)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leaf("model_name", "==", String.valueOf((char) 0xD800)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leaf("model_name", "~~", "(abcdef){128}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leaf("model_name", "~~", "a{1,130}")).isInstanceOf(IllegalArgumentException.class);
        assertThat(leaf("model_name", "~~", "a{1,}").bucket("caller", BARE, Instant.EPOCH))
                .isEqualTo("team");
        assertThatThrownBy(() -> conditions("""
                {"logic":"and"}"""))
                .isInstanceOf(IllegalArgumentException.class);
        String grouped = "{\"logic\":\"and\",\"children\":[" + String.join(",", Collections.nCopies(9, NAME)) + "]}";
        assertThatThrownBy(() -> conditions(grouped + "," + grouped)).isInstanceOf(IllegalArgumentException.class);
        assertThat(conditions(NAME.replace("\"operator\"", "\"negate\":false,\"operator\""))
                        .bucket("caller", BARE, Instant.EPOCH))
                .isEqualTo("team");
    }

    @Test
    void explicitCallerTagGroupingKeepsOldProviderGroupingAndOmitsMissingValues() {
        var body = """
            {"name":"key","group_by":"%s","window":"day","max_requests":1}""";
        var rule = LlmQuotaPolicy.fromJson(body.formatted("caller_tag:region"));
        var legacy = LlmQuotaPolicy.fromJson(body.formatted("tag:region"));
        var withoutCaller = SELECTED.withBudgetTags(LlmBudgetTags.EMPTY);
        var alternate = SELECTED.withBudgetTags(new LlmBudgetTags(Map.of("region", "west"), Map.of(), Map.of()));
        assertThat(rule.bucket("token", withoutCaller, Instant.EPOCH)).isNull();
        assertThat(rule.targetOnly()).isFalse();
        assertThat(legacy.targetOnly()).isTrue();
        assertThat(rule.bucket("token", SELECTED, Instant.EPOCH))
                .isNotNull()
                .isNotEqualTo(rule.bucket("token", alternate, Instant.EPOCH));
        assertThat(legacy.bucket("token", SELECTED, Instant.EPOCH))
                .isNotNull()
                .isEqualTo(legacy.bucket("token", alternate, Instant.EPOCH));
        var combined = LlmQuotaPolicy.fromJson(
                """
            {"name":"key","group_by":["tag:region","caller_tag:region","member"],"window":"day","max_requests":1}""");
        assertThat(combined.group().dimensions()).containsExactly("member", "caller_tag:region", "tag:region");
        assertThat(combined.bucket("token", withoutCaller, Instant.EPOCH)).isNull();
        assertThat(combined.bucket("token", SELECTED, Instant.EPOCH)).isNotNull();
        assertThat(combined.targetOnly()).isTrue();
        assertThatThrownBy(() -> LlmQuotaPolicy.fromJson(body.formatted("caller_tag:Upper")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void conditionsAreImplicitAndInAdditionToLegacyFilters() {
        var rule = LlmQuotaPolicy.fromJson(
                """
                {"name":"combined","window":"day","max_requests":1,"match":{"caller_id":"frank"},
                 "conditions":[%s,{"logic":"or","children":[%s,{"dimension":"model","operator":"in","value":["id","other"]}]}]}
                """
                        .formatted(NAME, MISSING));
        assertThat(rule.bucket("frank", BARE, Instant.EPOCH)).isEqualTo("team");
        assertThat(rule.bucket("frank", SELECTED, Instant.EPOCH)).isEqualTo("team");
        assertThat(rule.bucket("other", SELECTED, Instant.EPOCH)).isNull();
        assertThat(rule.toJson().path("conditions").size()).isEqualTo(2);
        assertThat(rule.targetOnly()).isFalse();
        assertThat(LlmQuotaPolicy.fromJson(rule.toJson().toString())).isEqualTo(rule);
        assertThat(conditions("").toJson().has("conditions")).isFalse();
        assertThat(conditions("").bucket("frank", BARE, Instant.EPOCH)).isEqualTo("team");
        assertThat(conditions(NAME + "," + MISSING).bucket("frank", BARE, Instant.EPOCH))
                .isNull();
    }

    @Test
    void missingValuesFailEvenNegatedLeavesButNotNegatedGroupsOrOrSiblings() {
        assertThat(conditions(MISSING).bucket("owner", BARE, Instant.EPOCH)).isNull();
        assertThat(conditions(MISSING).bucket("owner", SELECTED, Instant.EPOCH)).isEqualTo("team");
        for (var logic : List.of("and", "or")) {
            var group = conditions("""
                {"logic":"%s","negate":true,"children":[%s]}
                """
                    .formatted(logic, MISSING));
            assertThat(group.bucket("frank", BARE, Instant.EPOCH)).isEqualTo("team");
            assertThat(group.bucket("frank", SELECTED, Instant.EPOCH)).isNull();
        }
        assertThat(conditions(
                                """
                {"logic":"or","children":[%s,{"logic":"and","children":[%s]}]}
                """
                                        .formatted(MISSING, NAME))
                        .bucket("frank", BARE, Instant.EPOCH))
                .isEqualTo("team");
    }

    @Test
    void dimensionsUseTrustedInputsAndCombineTargetAndParentBeforeNegation() {
        for (var entry : Map.of(
                        "team",
                        "team",
                        "member",
                        "owner",
                        "api_key",
                        "token",
                        "caller",
                        "token",
                        "model",
                        "id",
                        "model_name",
                        "Chat-4",
                        "provider",
                        "primary",
                        "tag:region",
                        "east",
                        "model_tag:tier",
                        "gold",
                        "provider_key_tag:region",
                        "account")
                .entrySet()) {
            String dimension = entry.getKey();
            var rule = leaf(dimension, "==", entry.getValue());
            assertThat(rule.bucket("token", SELECTED, Instant.EPOCH))
                    .as(dimension)
                    .isEqualTo("team");
            assertThat(rule.targetOnly())
                    .as(dimension)
                    .isEqualTo(List.of("provider", "model_tag:tier", "provider_key_tag:region")
                            .contains(dimension));
            assertThat(leaf(dimension, "~=", entry.getValue()).bucket("token", SELECTED, Instant.EPOCH))
                    .as(dimension)
                    .isNull();
            assertThat(leaf(dimension, "==", entry.getValue().toUpperCase(java.util.Locale.ROOT))
                            .bucket("token", SELECTED, Instant.EPOCH))
                    .isNull();
            if (dimension.contains(":"))
                assertThat(leaf(dimension, "~=", entry.getValue()).bucket("token", BARE, Instant.EPOCH))
                        .isNull();
        }
        assertThat(leaf("model_tag:tier", "==", "silver").bucket("key", SELECTED, Instant.EPOCH))
                .isEqualTo("team");
        assertThat(leaf("model_tag:tier", "~=", "silver").bucket("key", SELECTED, Instant.EPOCH))
                .isNull();
        assertThat(leaf("model_tag:tier", "~=", "none").bucket("key", SELECTED, Instant.EPOCH))
                .isEqualTo("team");
        assertThat(leaf("model_name", "~~", "hat-").bucket("key", SELECTED, Instant.EPOCH))
                .isEqualTo("team");
        assertThat(leaf("model_name", "~~", "chat").bucket("key", SELECTED, Instant.EPOCH))
                .isNull();
        assertThat(leaf("provider", "~~", "^prim").bucket("key", SELECTED, Instant.EPOCH))
                .isEqualTo("team");
        assertThat(leaf("tag:region", "~~", "account").bucket("key", SELECTED, Instant.EPOCH))
                .isNull();
        assertThat(leaf("provider_key_tag:region", "~~", "provider").bucket("key", SELECTED, Instant.EPOCH))
                .isNull();
    }

    @Test
    void refusesMalformedTreesAndBoundsDepthLeavesMembershipAndRegexWork() {
        String group = "{\"logic\":\"and\",\"children\":[%s]}";
        String inner = group.formatted(NAME);
        String list = "{\"dimension\":\"provider\",\"operator\":\"in\",\"value\":[%s]}";
        assertThat(conditions(group.formatted(inner)).bucket("key", BARE, Instant.EPOCH))
                .isEqualTo("team");
        assertThat(conditions(String.join(",", Collections.nCopies(16, NAME))).bucket("key", BARE, Instant.EPOCH))
                .isEqualTo("team");
        String full = String.join(
                ",",
                java.util.stream.IntStream.range(0, 64)
                        .mapToObj(i -> "\"v" + i + "\"")
                        .toList());
        assertThat(conditions(list.formatted(full)).bucket("key", BARE, Instant.EPOCH))
                .isNull();
        assertThat(leaf("model_name", "~~", "界".repeat(85) + "x")).isNotNull();
        for (String invalid : List.of(
                "false",
                "{}",
                "null",
                "[]",
                "\"\"",
                group.formatted(""),
                group.formatted(group.formatted(inner)),
                group.formatted("null"),
                group.formatted(NAME).replace("and", "xor"),
                group.formatted(NAME).replace("\"logic\"", "\"value\":\"v\",\"logic\""),
                NAME.replace("\"dimension\"", "\"negate\":null,\"dimension\""),
                NAME.replace("\"dimension\"", "\"extra\":1,\"dimension\""),
                String.join(",", Collections.nCopies(17, NAME)),
                list.formatted(""),
                list.formatted(full + ",\"extra\""),
                list.formatted("1"),
                list.formatted("\"\""),
                list.formatted("\"x\",null"),
                list.formatted("\"x\"").replace("\"in\"", "\"==\""),
                NAME.replace("~*", "in"),
                NAME.replace("~*", "ipmatch"),
                NAME.replace("model_name", "api_key"),
                NAME.replace("model_name", "tag:Bad"),
                NAME.replace("model_name", "header:x"),
                NAME.replace("model_name", "model_tag:"),
                NAME.replace("model_name", "provider_key_tag:1"),
                NAME.replace("model_name", "member"),
                NAME.replace("model_name", "team"),
                NAME.replace("model_name", "model"))) {
            assertThatThrownBy(() -> conditions(invalid)).as(invalid).isInstanceOf(IllegalArgumentException.class);
        }
        for (String pattern : List.of("", "(", "x{129}", "(x{12}){12}", "界".repeat(86), "(?=x)", "[abc")) {
            assertThatThrownBy(() -> leaf("model_name", "~~", pattern)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : List.of("null", "true", "1", "{}")) {
            assertThatThrownBy(() -> LlmQuotaPolicy.fromJson(
                            """
                {"name":"fail","window":"hour","max_requests":1,"conditions":%s}"""
                                    .formatted(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static LlmQuotaPolicy.Definition leaf(String dimension, String op, String value) {
        return conditions(
                """
                {"dimension":"%s","operator":"%s","value":"%s"}""".formatted(dimension, op, value));
    }

    private static LlmQuotaPolicy.Definition conditions(String nodes) {
        return LlmQuotaPolicy.fromJson(
                """
                {"name":"example","window":"hour","max_requests":1,"conditions":[%s]}"""
                        .formatted(nodes));
    }
}
