package icu.funkye.clever.roots;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RootPolicyTest {
    private final RootPolicy policy = new RootPolicy(Set.of("https"), true, Set.of("/safe"));

    @Test
    void canonicalizesNetworkAndFileRoots() {
        assertThat(policy.canonicalize("HTTPS://EXAMPLE.COM:443")).isEqualTo("https://example.com/");
        assertThat(policy.canonicalize("file:///safe/a%20b")).isEqualTo("file:///safe/a%20b");
    }

    @Test
    void rejectsTraversalDoubleEncodingAuthorityAndPrefixEscape() {
        reject("file:///safe/%2e%2e/etc", "file_path_traversal");
        reject("file:///safe/%252fetc", "file_path_unsafe_encoding");
        reject("file://localhost/safe/a", "file_authority_not_allowed");
        reject("file:///other/a", "file_path_outside_allowed_prefix");
    }

    private void reject(String uri, String reason) {
        assertThatThrownBy(() -> policy.canonicalize(uri))
                .isInstanceOf(RootValidationException.class)
                .extracting(e -> ((RootValidationException) e).reasonCode())
                .isEqualTo(reason);
    }
}
