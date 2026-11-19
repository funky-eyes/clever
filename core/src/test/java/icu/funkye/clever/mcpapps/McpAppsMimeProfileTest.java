package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsMimeProfileTest {
    private static final McpAppsPolicy POLICY = new McpAppsPolicy(true);
    private static final String URI = "ui://widgets/main";

    @Test
    void acceptsExactlyOneMcpAppProfileAlongsideUnrelatedParameters() {
        for (String mimeType : List.of(
                "text/html;profile=mcp-app",
                "TEXT/HTML;PROFILE=MCP-APP",
                "text/html;charset=utf-8;profile=mcp-app",
                "text/html;profile=mcp-app;charset=utf-8",
                " text/html ; charset=utf-8 ; profile=mcp-app ")) {
            assertThatCode(() -> POLICY.validateUiResource(URI, mimeType, null))
                    .as(mimeType)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void rejectsDuplicateOrConflictingProfileParameters() {
        for (String mimeType : List.of(
                "text/html;profile=mcp-app;profile=mcp-app",
                "text/html;profile=other;profile=mcp-app",
                "text/html;profile=mcp-app;profile=other",
                "text/html;PROFILE=mcp-app;profile=MCP-APP")) {
            assertThatThrownBy(() -> POLICY.validateUiResource(URI, mimeType, null))
                    .as(mimeType)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("profile=mcp-app");
        }
    }

    @Test
    void rejectsMissingBlankOrMalformedMcpAppProfile() {
        for (String mimeType : List.of(
                "text/html",
                "text/html;charset=utf-8",
                "text/html;profile=",
                "text/html;profile=other",
                "text/html;profile=mcp-app=other",
                "application/xhtml+xml;profile=mcp-app")) {
            assertThatThrownBy(() -> POLICY.validateUiResource(URI, mimeType, null))
                    .as(mimeType)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("profile=mcp-app");
        }
    }
}
