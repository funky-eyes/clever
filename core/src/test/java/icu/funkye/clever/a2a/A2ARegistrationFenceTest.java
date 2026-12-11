package icu.funkye.clever.a2a;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class A2ARegistrationFenceTest {
    @Test
    void neverDispatchesAgainstDifferentOrDisabledRegistration() {
        var resolved = agent("expected", true, "original-owner");
        var caller = owner("original-owner");
        assertThat(A2ARegistrationFence.matchesRegistration(resolved, resolved, caller))
                .isTrue();
        assertThat(A2ARegistrationFence.matchesRegistration(resolved, null, caller))
                .isFalse();
        assertThat(A2ARegistrationFence.matchesRegistration(
                        resolved, agent("replacement", true, "original-owner"), caller))
                .isFalse();
        assertThat(A2ARegistrationFence.matchesRegistration(
                        resolved, agent("expected", false, "original-owner"), caller))
                .isFalse();
    }

    @Test
    void ownerChangeWithUnchangedVersionStillFencesPreDispatchRecord() {
        var resolved = agent("expected", true, "original-owner");
        var ownershipChanged = agent("expected", true, "current-owner");
        var caller = owner("current-owner");
        assertThat(A2ARegistrationFence.matchesRegistration(ownershipChanged, ownershipChanged, caller))
                .isTrue();
        assertThat(A2ARegistrationFence.matchesRegistration(resolved, ownershipChanged, caller))
                .isFalse();
        assertThat(A2ARegistrationFence.matchesRegistration(resolved, resolved, Principal.anonymous()))
                .isFalse();
    }

    private static Principal owner(String ownerId) {
        return new Principal(ownerId, CredentialType.SESSION, Set.of("a2a.invoke"), Set.of("owner-team"), false);
    }

    private static A2AAgentRecord agent(String id, boolean enabled, String ownerId) {
        return new A2AAgentRecord(
                id,
                "agent",
                "https://example.test/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                null,
                List.of(),
                null,
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                1L,
                1L,
                1L);
    }
}
