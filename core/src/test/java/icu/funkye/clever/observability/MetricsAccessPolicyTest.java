package icu.funkye.clever.observability;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsAccessPolicyTest {
    @Test
    void choosesFirstExternalAddressFromForwardedChainAndDeniesIt() {
        MetricsAccessPolicy policy = new MetricsAccessPolicy(() -> 0L);

        assertThat(policy.check(request("10.0.0.8", "10.1.2.3, 8.8.8.8, 172.16.1.4")))
                .isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
    }

    @Test
    void skipsSpecialUseAddressesAndFallsBackToTheLeftmostInternalAddress() {
        MetricsAccessPolicy policy = new MetricsAccessPolicy(() -> 0L);

        assertThat(policy.check(request("10.0.0.8", "198.51.100.7, 172.16.1.4, 10.1.2.3")))
                .isEqualTo(MetricsAccessPolicy.Decision.ALLOWED);
        assertThat(policy.check(request("10.0.0.8", "198.51.100.7, 8.8.8.8, 10.1.2.3")))
                .isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
    }

    @Test
    void rateLimitsBySocketPeerEvenWhenTheForwardedChainChanges() {
        AtomicLong clock = new AtomicLong();
        MetricsAccessPolicy policy = new MetricsAccessPolicy(clock::get);

        assertThat(policy.check(request("10.0.0.8", "10.1.2.3, 172.16.1.4")))
                .isEqualTo(MetricsAccessPolicy.Decision.ALLOWED);
        assertThat(policy.check(request("10.0.0.8", "10.1.2.3, 172.16.1.4")))
                .isEqualTo(MetricsAccessPolicy.Decision.RATE_LIMITED);
        assertThat(policy.check(request("10.0.0.8", "172.16.1.4")))
                .isEqualTo(MetricsAccessPolicy.Decision.RATE_LIMITED);
        assertThat(policy.check(request("10.0.0.9", "172.16.1.4"))).isEqualTo(MetricsAccessPolicy.Decision.ALLOWED);

        clock.addAndGet(1_000_000_000L);
        assertThat(policy.check(request("10.0.0.8", "10.1.2.3, 172.16.1.4")))
                .isEqualTo(MetricsAccessPolicy.Decision.ALLOWED);
    }

    @Test
    void rejectsPublicPeerEvenWhenItSuppliesAForwardedPrivateAddress() {
        MetricsAccessPolicy policy = new MetricsAccessPolicy(() -> 0L);

        assertThat(policy.check(request("8.8.4.4", "10.1.2.3"))).isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
    }

    @Test
    void acceptsPrivatePeerWithoutForwardedHeaderAndRejectsPublicPeer() {
        MetricsAccessPolicy policy = new MetricsAccessPolicy(() -> 0L);

        assertThat(policy.check(request("192.168.1.9"))).isEqualTo(MetricsAccessPolicy.Decision.ALLOWED);
        assertThat(policy.check(request("8.8.8.8"))).isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
    }

    @Test
    void rejectsMalformedOrOversizedForwardedChains() {
        MetricsAccessPolicy policy = new MetricsAccessPolicy(() -> 0L);
        String tooManyHops = String.join(",", java.util.Collections.nCopies(33, "10.0.0.1"));

        assertThat(policy.check(request("10.0.0.8", "unknown, 8.8.8.8")))
                .isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
        assertThat(policy.check(request("10.0.0.8", tooManyHops))).isEqualTo(MetricsAccessPolicy.Decision.FORBIDDEN);
    }

    private static GatewayRequest request(String peerIp, String... forwardedFor) {
        Map<String, List<String>> headers =
                forwardedFor.length == 0 ? Map.of() : Map.of("X-Forwarded-For", List.of(forwardedFor));
        return new GatewayRequest("GET", "/metrics", "", headers, new byte[0], new InetSocketAddress(peerIp, 12345));
    }
}
