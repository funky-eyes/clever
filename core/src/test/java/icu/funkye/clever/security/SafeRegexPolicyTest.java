package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class SafeRegexPolicyTest {
    @Test
    void allowsBoundedUsefulPatterns() {
        for (String pattern : List.of(
                "crypto",
                "^https?://.*trusted\\.example/",
                "^a{3}b{2}$",
                "^\\p{L}+$",
                "^\\Q.*|+\\E$")) {
            assertThat(SafeRegexPolicy.isSafe(pattern)).as(pattern).isTrue();
        }
    }

    @Test
    void rejectsUnanchoredVariableQuantifiers() {
        for (String pattern : List.of(
                "a*b",
                "a+b",
                "a{0,100}b")) {
            assertThat(SafeRegexPolicy.isSafe(pattern)).as(pattern).isFalse();
        }
    }

    @Test
    void rejectsMultipleIndependentVariableQuantifiers() {
        for (String pattern : List.of(
                "^a*a*b$",
                "^a*a*a*a*a*b$",
                "^.*foo.*$",
                "^a{0,100}a*b$")) {
            assertThat(SafeRegexPolicy.isSafe(pattern)).as(pattern).isFalse();
        }
    }

    @Test
    void rejectsNestedAndAlternatingBacktrackingShapes() {
        for (String pattern : List.of(
                "^(a+)+$",
                "^(a|aa)b$",
                "^(a|aa)(a|aa)b$")) {
            assertThat(SafeRegexPolicy.isSafe(pattern)).as(pattern).isFalse();
        }
    }

    @Test
    void boundsOptionalAndExactQuantifiers() {
        assertThat(SafeRegexPolicy.isSafe("^a?a?a?a?a?a?a?a?a?$" )).isTrue();
        assertThat(SafeRegexPolicy.isSafe("^a?a?a?a?a?a?a?a?a?a?$" )).isFalse();
        assertThat(SafeRegexPolicy.isSafe("^a{16384}$")).isTrue();
        assertThat(SafeRegexPolicy.isSafe("^a{16385}$")).isFalse();
    }

    @Test
    void rejectsBackreferencesAndAdvancedGroups() {
        for (String pattern : List.of(
                "^(a)\\1$",
                "^(?<name>a)\\k<name>$",
                "^(?=a)a$",
                "^(?!a)b$")) {
            assertThat(SafeRegexPolicy.isSafe(pattern)).as(pattern).isFalse();
        }
    }
}
