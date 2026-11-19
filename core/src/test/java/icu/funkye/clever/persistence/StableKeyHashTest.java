package icu.funkye.clever.persistence;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StableKeyHashTest {
    @Test
    void tupleEncodingIsStableAndUnambiguous() {
        assertThat(StableKeyHash.composite("ab", "c")).hasSize(64).isNotEqualTo(StableKeyHash.composite("a", "bc"));
        assertThat(StableKeyHash.composite("issuer", "subject"))
                .isEqualTo(StableKeyHash.composite("issuer", "subject"));
    }
}
