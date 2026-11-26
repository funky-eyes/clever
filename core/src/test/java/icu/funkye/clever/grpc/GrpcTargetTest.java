package icu.funkye.clever.grpc;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcTargetTest {
    @Test
    void parsesAndCanonicalizesDnsAndIpv6Targets() {
        assertThat(GrpcTarget.parse("Payments.Example.COM.:443").authority()).isEqualTo("payments.example.com:443");
        assertThat(GrpcTarget.parse("[2001:db8::1]:50051").authority()).isEqualTo("[2001:db8::1]:50051");
    }

    @Test
    void rejectsUrlsCredentialsPathsAndAmbiguousIpv6() {
        assertThatThrownBy(() -> GrpcTarget.parse("https://example.com:443"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("user@example.com:443")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:443/path")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("2001:db8::1:50051")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingOrOutOfRangePorts() {
        assertThatThrownBy(() -> GrpcTarget.parse("example.com")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:65536")).isInstanceOf(IllegalArgumentException.class);
    }
}
