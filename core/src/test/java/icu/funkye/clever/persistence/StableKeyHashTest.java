package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StableKeyHashTest {
    @Test
    void tupleEncodingIsStableAndUnambiguous() {
        assertThat(StableKeyHash.composite("ab", "c"))
                .hasSize(64)
                .isNotEqualTo(StableKeyHash.composite("a", "bc"));
        assertThat(StableKeyHash.composite("issuer", "subject"))
                .isEqualTo(StableKeyHash.composite("issuer", "subject"));
    }
}
