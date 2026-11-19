package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceFilterPluginTest {
    private final ResourceFilterPlugin plugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
            true,
            128,
            Set.of("https"),
            Set.of("blocked.example"),
            List.of(new ResourceFilterPlugin.ContentFilter("secret = hunter2", "secret=***"))));

    @Test
    void blocksProtocolOutsideAllowlist() {
        var context = new ResourcePreFetchContext(
                "file:///etc/passwd",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void blocksCanonicalHostAndSubdomainsEvenWithUserInfo() {
        var direct = new ResourcePreFetchContext(
                "https://good.example@BLOCKED.example./a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        var child = new ResourcePreFetchContext(
                "https://api.blocked.example/a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(plugin.onResourcePreFetch(direct).allowed()).isFalse();
        assertThat(plugin.onResourcePreFetch(child).allowed()).isFalse();
    }

    @Test
    void deniesAmbiguousAuthorityInsteadOfPropagatingParserFailure() {
        for (String uri : List.of(
                "https://exa%6Dple.com/a",
                "https://foo+bar.example/a", "https://foo%40bar.example/a", "https://foo%3A443.example/a")) {
            var context = new ResourcePreFetchContext(
                    uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
            PluginDecision decision = plugin.onResourcePreFetch(context);
            assertThat(decision.allowed()).as(uri).isFalse();
        }
    }

    @Test
    void deniesMalformedHttpAuthorityAndMissingHost() {
        for (String uri : List.of(
                "https://trusted.example:evil/a",
                "https://trusted.example:443.evil/a",
                "https://trusted.example:65536/a",
                "https://user@evil@trusted.example/a",
                "https:///missing-host")) {
            var context = new ResourcePreFetchContext(
                    uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
            PluginDecision decision = plugin.onResourcePreFetch(context);
            assertThat(decision.allowed()).as(uri).isFalse();
        }
    }

    @Test
    void deniesLossyIdnAndOverlongHttpHosts() {
        ResourceFilterPlugin strict = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 128, Set.of("https"), Set.of(), List.of()));
        String tooLong = String.join(".", "a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(63));
        for (String uri : List.of(
                "https://fa\u00df.de/a",
                "https://soft\u00adhyphen.de/a",
                "https://join\u200der.de/a",
                "https://pay\u03c2pal.com/a",
                "https://" + tooLong + "/a")) {
            var context = new ResourcePreFetchContext(
                    uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(strict.onResourcePreFetch(context).allowed()).as(uri).isFalse();
        }
    }

    @Test
    void blocksStandardAndMappedLoopbackHosts() {
        ResourceFilterPlugin ipPlugin = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 128, Set.of("https"), Set.of("127.0.0.1"), List.of()));
        for (String uri : List.of("https://127.0.0.1/a", "https://[::ffff:127.0.0.1]/a")) {
            var context = new ResourcePreFetchContext(
                    uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(ipPlugin.onResourcePreFetch(context).allowed()).as(uri).isFalse();
        }
    }

    @Test
    void deniesAmbiguousNumericIpv4Hosts() {
        ResourceFilterPlugin ipPlugin = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 128, Set.of("https"), Set.of(), List.of()));
        for (String uri : List.of(
                "https://010.0.0.1/a",
                "https://0177.0.0.1/a",
                "https://09.0.0.1/a",
                "https://127.1/a",
                "https://2130706433/a",
                "https://0x7f000001/a")) {
            var context = new ResourcePreFetchContext(
                    uri, JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(ipPlugin.onResourcePreFetch(context).allowed()).as(uri).isFalse();
        }
    }

    @Test
    void blocksReturnedContentUriIndependentlyOfParentReadUri() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://api.blocked.example/child.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext(
                "https://docs.example/directory", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isFalse();
    }

    @Test
    void redactsTextWithoutChangingOtherResourceContentFields() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "name=alice secret = hunter2");
        var context = new ResourcePostFetchContext(
                "https://docs.example/a.txt", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        PluginDecision decision = plugin.onResourcePostFetch(context);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().path("text").asText()).isEqualTo("name=alice secret=***");
        assertThat(decision.value().path("mimeType").asText()).isEqualTo("text/plain");
    }

    @Test
    void rejectsTextAndBlobTogetherInsteadOfLeavingAnUnfilteredBlobBypass() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "secret=hunter2");
        content.put("blob", "c2VjcmV0PWh1bnRlcjI=");
        var context = new ResourcePostFetchContext(
                "https://docs.example/a.txt", content, null, "anonymous", Set.of(), Set.of(), "", "model");

        PluginDecision decision = plugin.onResourcePostFetch(context);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("exactly one");
    }

    @Test
    void validatesBlobBase64SyntaxAndDecodedSize() {
        ResourceFilterPlugin tiny = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 3, Set.of("https"), Set.of(), List.of()));

        for (String blob : List.of("AQID", "AQI", "")) {
            ObjectNode content = JsonNodeFactory.instance.objectNode();
            content.put("uri", "https://docs.example/a.bin");
            content.put("blob", blob);
            var context = new ResourcePostFetchContext(
                    "https://docs.example/a.bin", content, null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(tiny.onResourcePostFetch(context).allowed()).as(blob).isTrue();
        }

        for (String blob : List.of("A", "AA=A", "AA==\n", "-_")) {
            ObjectNode content = JsonNodeFactory.instance.objectNode();
            content.put("uri", "https://docs.example/a.bin");
            content.put("blob", blob);
            var context = new ResourcePostFetchContext(
                    "https://docs.example/a.bin", content, null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(tiny.onResourcePostFetch(context).allowed()).as(blob).isFalse();
        }

        ObjectNode oversized = JsonNodeFactory.instance.objectNode();
        oversized.put("uri", "https://docs.example/a.bin");
        oversized.put("blob", "AQIDBA==");
        var oversizedContext = new ResourcePostFetchContext(
                "https://docs.example/a.bin", oversized, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(tiny.onResourcePostFetch(oversizedContext).allowed()).isFalse();
    }

    @Test
    void rejectsMissingOrWrongTypedResourcePayload() {
        ObjectNode missing = JsonNodeFactory.instance.objectNode();
        missing.put("uri", "https://docs.example/a");
        ObjectNode wrongText = missing.deepCopy();
        wrongText.set("text", JsonNodeFactory.instance.objectNode());
        ObjectNode wrongBlob = missing.deepCopy();
        wrongBlob.set("blob", JsonNodeFactory.instance.arrayNode());

        for (ObjectNode content : List.of(missing, wrongText, wrongBlob)) {
            var context = new ResourcePostFetchContext(
                    "https://docs.example/a", content, null, "anonymous", Set.of(), Set.of(), "", "model");
            assertThat(plugin.onResourcePostFetch(context).allowed()).isFalse();
        }
    }

    @Test
    void usesUtf8ByteLimitRatherThanJavaCharacterCount() {
        ResourceFilterPlugin tiny = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 3, Set.of("https"), Set.of(), List.of()));
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "éé");
        var context = new ResourcePostFetchContext(
                "https://docs.example/a.txt", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(tiny.onResourcePostFetch(context).allowed()).isFalse();
    }

    @Test
    void rejectsLossyIdnBlockedDomainConfiguration() {
        for (String domain : List.of("fa\u00df.de", "soft\u00adhyphen.de", "join\u200der.de", "pay\u03c2pal.com")) {
            assertThatThrownBy(() ->
                            new ResourceFilterPlugin.Config(true, 128, Set.of("https"), Set.of(domain), List.of()))
                    .as(domain)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous IDN mapping");
        }
    }

    @Test
    void rejectsEndpointSyntaxInBlockedDomainConfiguration() {
        for (String domain : List.of(
                "blocked.example:443",
                "blocked.example:evil",
                "[::1]:443",
                "user@blocked.example",
                "[blocked.example]",
                "[127.0.0.1]",
                "[v1.fe80]")) {
            assertThatThrownBy(() ->
                            new ResourceFilterPlugin.Config(true, 128, Set.of("https"), Set.of(domain), List.of()))
                    .as(domain)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsNestedQuantifierRegexAtConfigurationBoundary() {
        assertThatThrownBy(() -> new ResourceFilterPlugin.ContentFilter("(a+)+$", "***"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsafe");
    }

    @Test
    void boundsRegexInputEvenWhenContentSizeLimitIsHigher() {
        ResourceFilterPlugin bounded = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true,
                1_000_000,
                Set.of("https"),
                Set.of(),
                List.of(new ResourceFilterPlugin.ContentFilter("secret", "***"))));
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "a".repeat(20_000));
        var context = new ResourcePostFetchContext(
                "https://docs.example/a.txt", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(bounded.onResourcePostFetch(context).allowed()).isFalse();
    }
}
