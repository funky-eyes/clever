package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import icu.funkye.clever.plugins.builtin.URLReputationPlugin;
import org.junit.jupiter.api.Test;

import java.net.IDN;
import java.time.Duration;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class URLReputationPluginTest {
    @Test
    void serviceLoaderCatalogContainsUrlReputationProvider() {
        assertThat(ServiceLoader.load(CleverPlugin.class).stream()
                        .map(ServiceLoader.Provider::type)
                        .map(Class::getName))
                .contains("icu.funkye.clever.plugins.builtin.URLReputationPlugin");
    }

    @Test
    void validatesBothRequestedAndReturnedResourceUris() {
        URLReputationPlugin plugin = new URLReputationPlugin(
                new URLReputationPlugin.Config(true, Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true));
        assertThat(plugin.hooks())
                .containsExactlyInAnyOrder(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
    }

    @Test
    void remainsDisabledUnlessExplicitlyEnabled() {
        URLReputationPlugin plugin = new URLReputationPlugin(
                new URLReputationPlugin.Config(false, Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true));
        assertThat(plugin.mode()).isEqualTo(PluginMode.DISABLED);
    }

    @Test
    void installedButDisabledPluginDoesNotAffectResourcePipeline() throws Exception {
        URLReputationPlugin plugin = new URLReputationPlugin(
                new URLReputationPlugin.Config(false, Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            ResourceFetchInput input = pipeline.beforeResource(
                    "http://plain.example/private", JsonNodeFactory.instance.objectNode(), null, "server", "model");
            assertThat(input.uri()).isEqualTo("http://plain.example/private");
        }
    }

    @Test
    void allowlistPrecedesHttpsGateAndDenialDoesNotLeakUrl() {
        URLReputationPlugin plugin = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of("trusted.internal"), List.of(), Set.of(), List.of(), false, 3.65d, true));
        var allowed = new ResourcePreFetchContext(
                "http://trusted.internal/a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(plugin.onResourcePreFetch(allowed).allowed()).isTrue();

        var blocked = new ResourcePreFetchContext(
                "http://secret.example/private",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        PluginDecision decision = plugin.onResourcePreFetch(blocked);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason())
                .contains("insecure_scheme")
                .doesNotContain("secret.example")
                .doesNotContain("/private");
    }

    @Test
    void blocksReturnedContentUriIndependentlyOfParentReadUri() {
        URLReputationPlugin plugin = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of(), List.of(), Set.of("bad.example"), List.of(), false, 3.65d, false));
        var content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://api.bad.example/child.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext(
                "https://docs.example/directory", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).reason()).contains("blocked_domain");
    }

    @Test
    void blocksConfiguredDomainsIllegalTldsAndUnicodeHomographs() {
        URLReputationPlugin blockedDomain = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of(), List.of(), Set.of("bad.example"), List.of(), false, 3.65d, false));
        var bad = new ResourcePreFetchContext(
                "https://api.bad.example/a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(blockedDomain.onResourcePreFetch(bad).reason()).contains("blocked_domain");

        URLReputationPlugin heuristics = new URLReputationPlugin(
                new URLReputationPlugin.Config(true, Set.of(), List.of(), Set.of(), List.of(), true, 8.0d, true));
        var badTld = new ResourcePreFetchContext(
                "https://test.daks/a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(heuristics.onResourcePreFetch(badTld).reason()).contains("illegal_tld");

        String mixed = IDN.toASCII("p\u0430ypal.com");
        var homograph = new ResourcePreFetchContext(
                "https://" + mixed + "/a",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(heuristics.onResourcePreFetch(homograph).reason()).contains("unicode_spoofing");
    }
}
