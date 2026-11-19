package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class FileTypeAllowlistPluginTest {
    @Test
    void preFetchDefersMissingExtensionButRejectsExplicitDisallowedExtension() {
        FileTypeAllowlistPlugin plugin = plugin(Set.of(), Set.of(".txt"));

        assertThat(plugin.onResourcePreFetch(pre("https://docs.example/download"))
                        .allowed())
                .isTrue();
        assertThat(plugin.onResourcePreFetch(pre("https://docs.example/file.exe"))
                        .allowed())
                .isFalse();
    }

    @Test
    void defaultModePreservesOptionalExtensionEvidence() {
        FileTypeAllowlistPlugin plugin = plugin(Set.of(), Set.of(".txt"));

        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/download", null)))
                        .allowed())
                .isTrue();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.txt", null)))
                        .allowed())
                .isTrue();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.exe", null)))
                        .allowed())
                .isFalse();
    }

    @Test
    void strictModeRequiresConfiguredExtensionEvidence() {
        FileTypeAllowlistPlugin plugin = strictPlugin(Set.of(), Set.of(".txt"));

        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/download", null)))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.txt", null)))
                        .allowed())
                .isTrue();
    }

    @Test
    void percentEncodedDotDoesNotBecomeFileTypeEvidence() {
        FileTypeAllowlistPlugin compatible = plugin(Set.of(), Set.of(".txt"));
        FileTypeAllowlistPlugin strict = strictPlugin(Set.of(), Set.of(".txt"));
        String encoded = "https://docs.example/file%2Etxt";

        assertThat(compatible.onResourcePreFetch(pre(encoded)).allowed()).isTrue();
        assertThat(compatible.onResourcePostFetch(post(content(encoded, null))).allowed())
                .isTrue();
        assertThat(strict.onResourcePostFetch(post(content(encoded, null))).allowed())
                .isFalse();
    }

    @Test
    void compoundExtensionsMatchTheConfiguredSuffix() {
        FileTypeAllowlistPlugin plugin = plugin(Set.of(), Set.of(".tar.gz"));

        assertThat(plugin.onResourcePreFetch(pre("https://docs.example/archive.tar.gz"))
                        .allowed())
                .isTrue();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/archive.tar.gz", null)))
                        .allowed())
                .isTrue();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/archive.gz", null)))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/archive.tar.gz.exe", null)))
                        .allowed())
                .isFalse();
    }

    @Test
    void defaultModePreservesOptionalMimeEvidenceButRejectsMalformedValues() {
        FileTypeAllowlistPlugin plugin = plugin(Set.of("text/plain"), Set.of());

        ObjectNode missing = content("https://docs.example/download", null);
        ObjectNode wrongType = content("https://docs.example/download", null);
        wrongType.set("mimeType", JsonNodeFactory.instance.objectNode());
        ObjectNode allowed = content("https://docs.example/download", "text/plain");

        assertThat(plugin.onResourcePostFetch(post(missing)).allowed()).isTrue();
        assertThat(plugin.onResourcePostFetch(post(wrongType)).allowed()).isFalse();
        assertThat(plugin.onResourcePostFetch(post(allowed)).allowed()).isTrue();
    }

    @Test
    void strictModeRequiresConfiguredMimeEvidence() {
        FileTypeAllowlistPlugin plugin = strictPlugin(Set.of("text/plain"), Set.of());

        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/download", null)))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/download", "text/plain")))
                        .allowed())
                .isTrue();
    }

    @Test
    void mimeAliasesMustBeWellTypedAndAgree() {
        FileTypeAllowlistPlugin plugin = plugin(Set.of("text/plain"), Set.of());

        ObjectNode snakeOnly = content("https://docs.example/download", null);
        snakeOnly.put("mime_type", "text/plain");
        ObjectNode same = content("https://docs.example/download", "Text/Plain");
        same.put("mime_type", "text/plain");
        ObjectNode conflict = content("https://docs.example/download", "text/plain");
        conflict.put("mime_type", "application/octet-stream");
        ObjectNode malformedAlias = content("https://docs.example/download", "text/plain");
        malformedAlias.set("mime_type", JsonNodeFactory.instance.objectNode());

        assertThat(plugin.onResourcePostFetch(post(snakeOnly)).allowed()).isTrue();
        assertThat(plugin.onResourcePostFetch(post(same)).allowed()).isTrue();
        assertThat(plugin.onResourcePostFetch(post(conflict)).allowed()).isFalse();
        assertThat(plugin.onResourcePostFetch(post(malformedAlias)).allowed()).isFalse();
    }

    @Test
    void strictModeRequiresEveryConfiguredDimension() {
        FileTypeAllowlistPlugin plugin = strictPlugin(Set.of("text/plain"), Set.of(".txt"));

        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.txt", null)))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/download", "text/plain")))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.txt", "application/json")))
                        .allowed())
                .isFalse();
        assertThat(plugin.onResourcePostFetch(post(content("https://docs.example/file.txt", "text/plain")))
                        .allowed())
                .isTrue();
    }

    private static FileTypeAllowlistPlugin plugin(Set<String> mimeTypes, Set<String> extensions) {
        return new FileTypeAllowlistPlugin(new FileTypeAllowlistPlugin.Config(true, mimeTypes, extensions));
    }

    private static FileTypeAllowlistPlugin strictPlugin(Set<String> mimeTypes, Set<String> extensions) {
        return new FileTypeAllowlistPlugin(new FileTypeAllowlistPlugin.Config(true, mimeTypes, extensions, true));
    }

    private static ResourcePreFetchContext pre(String uri) {
        return new ResourcePreFetchContext(
                uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
    }

    private static ResourcePostFetchContext post(ObjectNode content) {
        return new ResourcePostFetchContext(
                content.path("uri").asText(), content, null, "anonymous", Set.of(), Set.of(), "", "model");
    }

    private static ObjectNode content(String uri, String mimeType) {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", uri);
        if (mimeType != null) content.put("mimeType", mimeType);
        content.put("text", "hello");
        return content;
    }
}
