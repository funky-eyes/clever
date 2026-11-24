package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.Principal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginConcurrencySettingsTest {
    @Test
    void absentOrZeroConfigurationIsUnlimitedAndPositiveValueEnablesLimit() {
        assertThat(PluginExecutionSettings.from(Map.of()).maxConcurrent()).isZero();
        assertThat(PluginExecutionSettings.from(Map.of("CLEVER_PLUGIN_MAX_CONCURRENT", "0"))
                        .maxConcurrent())
                .isZero();
        assertThat(PluginExecutionSettings.from(Map.of("CLEVER_PLUGIN_MAX_CONCURRENT", "3"))
                        .maxConcurrent())
                .isEqualTo(3);
        assertThatThrownBy(() -> PluginExecutionSettings.from(Map.of("CLEVER_PLUGIN_MAX_CONCURRENT", "-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultAllowsMoreThanSixtyFourConcurrentPluginCalls() throws Exception {
        int count = 80;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var json = JsonMapper.builderWithJackson2Defaults().build();
        CleverPlugin plugin = new CleverPlugin() {
            @Override
            public String name() {
                return "concurrency-test";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PluginDecision.allow(context.arguments());
            }
        };
        try (var pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(plugin)),
                        new PluginExecutionSettings(Duration.ofSeconds(10)));
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var tasks = new ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < count; i++) {
                    tasks.add(executor.submit(() -> {
                        pipeline.beforeTool("echo", json.createObjectNode(), Principal.bootstrap(), "", "model");
                        return null;
                    }));
                }
                assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
    }
}
