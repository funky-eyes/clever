package icu.funkye.clever.server;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NettyChannelMetricsHandlerTest {
    @Test
    void recordsOpenAndCloseWithoutRuntimeIdentifiers() {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        EmbeddedChannel channel = new EmbeddedChannel(new NettyChannelMetricsHandler(metrics, "tcp"));

        assertThat(metrics.prometheus())
                .contains("clever_netty_channels_opened_total{kind=\"tcp\"} 1")
                .contains("clever_netty_channels_active{kind=\"tcp\"} 1");

        channel.finishAndReleaseAll();

        assertThat(metrics.prometheus())
                .contains("clever_netty_channels_closed_total{kind=\"tcp\"} 1")
                .contains("clever_netty_channels_active{kind=\"tcp\"} 0");
    }
}
