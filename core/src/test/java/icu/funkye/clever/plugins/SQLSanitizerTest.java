package icu.funkye.clever.plugins;

import icu.funkye.clever.plugins.builtin.SQLSanitizer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SQLSanitizerTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final SQLSanitizer plugin = new SQLSanitizer();

    @Test
    void blocksDangerousStatementsAndMassMutations() throws Exception {
        JsonNode config = JSON.readTree("{}");
        assertThat(plugin.onToolPreInvoke(context("DROP TABLE users"), config).allowed())
                .isFalse();
        assertThat(plugin.onToolPreInvoke(context("DELETE FROM users"), config).allowed())
                .isFalse();
        assertThat(plugin.onToolPreInvoke(context("UPDATE users SET active=0"), config)
                        .allowed())
                .isFalse();
        assertThat(plugin.onToolPreInvoke(context("UPDATE users SET active=? WHERE id=?"), config)
                        .allowed())
                .isTrue();
    }

    @Test
    void stripsCommentsWithoutTreatingQuotedCommentMarkersAsComments() throws Exception {
        JsonNode config = JSON.readTree("{\"strip_comments\":true,\"block_on_violation\":false}");
        PluginDecision decision = plugin.onToolPreInvoke(
                context("SELECT '-- literal' AS x /* remove */ FROM users -- tail\nWHERE id=?"), config);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().path("sql").asText())
                .contains("'-- literal'")
                .doesNotContain("remove", "tail")
                .contains("WHERE id=?");
    }

    @Test
    void parameterizationAndRegexConfigAreValidated() throws Exception {
        JsonNode config = JSON.readTree("{\"require_parameterization\":true}");
        assertThat(plugin.onToolPreInvoke(context("SELECT * FROM users WHERE id=42"), config)
                        .allowed())
                .isFalse();
        assertThat(plugin.onToolPreInvoke(context("SELECT * FROM users WHERE id=?"), config)
                        .allowed())
                .isTrue();
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"blocked_statements\":[\"[invalid\"]}")))
                .isNotEmpty();
    }

    private static ToolPreInvokeContext context(String sql) {
        var args = JSON.createObjectNode().put("sql", sql);
        return new ToolPreInvokeContext(
                "query_db",
                args,
                "user-1",
                "session",
                Set.of("tools.execute"),
                Set.of("finance"),
                "server-finance",
                "model",
                "finance");
    }
}
