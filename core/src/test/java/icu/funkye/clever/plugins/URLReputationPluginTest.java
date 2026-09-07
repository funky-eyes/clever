package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import icu.funkye.clever.plugins.builtin.URLReputationPlugin;
import java.net.IDN;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class URLReputationPluginTest {
    @Test
    void remainsDisabledUnlessExplicitlyEnabled() {
        URLReputationPlugin plugin = new URLReputationPlugin(new URLReputationPlugin.Config(
                false, Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true));
        assertThat(plugin.mode()).isEqualTo(PluginMode.DISABLED);
    }

    @Test
    void allowlistPrecedesHttpsGateAndDenialDoesNotLeakUrl() {
        URLReputationPlugin plugin = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of("trusted.internal"), List.of(), Set.of(), List.of(), false, 3.65d, true));
        var allowed = new ResourcePreFetchContext("http://trusted.internal/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(allowed).allowed()).isTrue();

        var blocked = new ResourcePreFetchContext("http://secret.example/private", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        PluginDecision decision = plugin.onResourcePreFetch(blocked);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("insecure_scheme")
                .doesNotContain("secret.example")
                .doesNotContain("/private");
    }

    @Test
    void blocksConfiguredDomainsAndUnicodeHomographs() {
        URLReputationPlugin blockedDomain = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of(), List.of(), Set.of("bad.example"), List.of(), false, 3.65d, false));
        var bad = new ResourcePreFetchContext("https://api.bad.example/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(blockedDomain.onResourcePreFetch(bad).reason()).contains("blocked_domain");

        URLReputationPlugin unicode = new URLReputationPlugin(new URLReputationPlugin.Config(
                true, Set.of(), List.of(), Set.of(), List.of(), true, 8.0d, true));
        String mixed = IDN.toASCII("p\u0430ypal.com");
        var homograph = new ResourcePreFetchContext("https://" + mixed + "/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(unicode.onResourcePreFetch(homograph).reason()).contains("unicode_spoofing");
    }
}
