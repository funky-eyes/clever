package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpstreamTargetPolicyTest {
    @Test
    void rejectsPrivateLoopbackLinkLocalAndUnroutableByDefault() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of(), false);
        assertThatThrownBy(() -> policy.validate("http://10.0.0.1/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://127.0.0.1/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://169.254.169.254/latest/meta-data"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://0.0.0.0/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://[fd00::1]/mcp")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void permitsLoopbackMcpGatewaysExceptCleverTcpListener() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of(), false);

        assertThat(policy.validateMcpGatewayUrl("http://127.0.0.1:18081/mcp", 6011)
                        .getHost())
                .isEqualTo("127.0.0.1");
        assertThatThrownBy(() -> policy.validateMcpGatewayUrl("http://127.0.0.1:6011/mcp", 6011))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Clever's TCP listener");
        assertThatThrownBy(() -> policy.validateMcpGatewayUrl("https://127.0.0.1/mcp", 443))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Clever's TCP listener");
        assertThatThrownBy(() -> policy.validateMcpGatewayUrl("http://10.0.0.2/mcp", 6011))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://127.0.0.1:18081/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void allowsExplicitPrivateTargetsWithoutOpeningEveryPrivateNetwork() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("10.0.0.1", "localhost"), false);
        assertThat(policy.validate("http://10.0.0.1:8080/mcp").getHost()).isEqualTo("10.0.0.1");
        assertThat(policy.validate("http://localhost:8080/mcp").getHost()).isEqualTo("localhost");
        assertThatThrownBy(() -> policy.validate("http://10.0.0.2/mcp")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void broadPrivateNetworkOptInStillRejectsUnroutableAddresses() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of(), true);
        assertThat(policy.validate("http://10.0.0.2/mcp").getHost()).isEqualTo("10.0.0.2");
        assertThatThrownBy(() -> policy.validate("http://127.0.0.1/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://169.254.169.254/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://0.0.0.0/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://224.0.0.1/mcp")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hostPortValidationReusesPrivateNetworkPolicyForGrpcTargets() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("10.0.0.1", "localhost"), false);
        policy.validateHostPort("10.0.0.1", 50051);
        policy.validateHostPort("localhost", 50051);
        assertThatThrownBy(() -> policy.validateHostPort("10.0.0.2", 50051))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateHostPort("0.0.0.0", 50051))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateHostPort("example.com/path", 50051))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateHostPort("example.com", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsCredentialBearingAndFragmentUrls() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of(), true);
        assertThatThrownBy(() -> policy.validate("http://user:pass@10.0.0.2/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validate("http://10.0.0.2/mcp#fragment"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
