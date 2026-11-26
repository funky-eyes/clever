package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.persistence.StableKeyHash;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OIDC identity and invitation candidates from a caller-owned consistent transaction.
 * This index does not verify a token, grant permissions, or consume an invitation.
 */
final class JdbcOidcIdentitySnapshot {
    enum State {
        MAPPED,
        NEEDS_PROVISIONING,
        PENDING_INVITATION
    }

    record Resolution(State state, String userId) {}

    private record ExternalIdentity(String issuer, String subject, String userId) {}

    private record PendingInvitation(
            String id, String teamId, String issuer, String type, String value, String role, long createdAt) {}

    private final Map<String, ExternalIdentity> identities;
    private final Map<String, Set<PendingInvitation>> invitations;

    private JdbcOidcIdentitySnapshot(
            Map<String, ExternalIdentity> identities, Map<String, Set<PendingInvitation>> invitations) {
        this.identities = Map.copyOf(identities);
        Map<String, Set<PendingInvitation>> frozen = new HashMap<>();
        invitations.forEach((key, value) -> frozen.put(key, Set.copyOf(value)));
        this.invitations = Map.copyOf(frozen);
    }

    static JdbcOidcIdentitySnapshot load(Connection connection) throws SQLException {
        Map<String, ExternalIdentity> identities = new HashMap<>();
        try (var statement = connection.prepareStatement(
                        "SELECT identity_hash,issuer,subject,user_id FROM clever_external_identity");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String hash = canonicalHash(rows.getString("identity_hash"));
                var identity = new ExternalIdentity(
                        rows.getString("issuer"), rows.getString("subject"), rows.getString("user_id"));
                if (identity.issuer() == null
                        || identity.subject() == null
                        || identity.userId() == null
                        || identities.putIfAbsent(hash, identity) != null) {
                    throw new SQLException("Invalid external identity snapshot");
                }
            }
        }
        Map<String, Set<PendingInvitation>> invitations = new HashMap<>();
        try (var statement = connection.prepareStatement(
                        "SELECT id,team_id,issuer,match_type,match_value,role_name,created_at,match_hash FROM clever_pending_external_team_member");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String hash = canonicalHash(rows.getString("match_hash"));
                var invitation = new PendingInvitation(
                        rows.getString("id"),
                        rows.getString("team_id"),
                        rows.getString("issuer"),
                        rows.getString("match_type"),
                        rows.getString("match_value"),
                        rows.getString("role_name"),
                        rows.getLong("created_at"));
                if (invitation.id() == null
                        || invitation.teamId() == null
                        || invitation.issuer() == null
                        || invitation.type() == null
                        || invitation.value() == null
                        || invitation.role() == null) {
                    throw new SQLException("Invalid pending invitation snapshot");
                }
                invitations.computeIfAbsent(hash, ignored -> new HashSet<>()).add(invitation);
            }
        }
        return new JdbcOidcIdentitySnapshot(identities, invitations);
    }

    Resolution resolve(String issuer, String subject, String email, boolean emailVerified)
            throws AuthenticationException {
        if (issuer == null
                || issuer.isBlank()
                || issuer.length() > 1024
                || subject == null
                || subject.isBlank()
                || subject.length() > 1024) {
            throw new AuthenticationException("Invalid OIDC identity");
        }
        String verifiedEmail = !emailVerified || email == null || email.isBlank()
                ? null
                : email.trim().toLowerCase(Locale.ROOT);
        if (hasPending(issuer, "subject", subject)
                || (verifiedEmail != null && hasPending(issuer, "verified_email", verifiedEmail))) {
            return new Resolution(State.PENDING_INVITATION, null);
        }
        ExternalIdentity identity = identities.get(StableKeyHash.composite(issuer, subject));
        if (identity == null || !issuer.equals(identity.issuer()) || !subject.equals(identity.subject())) {
            return new Resolution(State.NEEDS_PROVISIONING, null);
        }
        return new Resolution(State.MAPPED, identity.userId());
    }

    boolean sameData(JdbcOidcIdentitySnapshot other) {
        return other != null && identities.equals(other.identities) && invitations.equals(other.invitations);
    }

    private boolean hasPending(String issuer, String type, String value) {
        String hash = StableKeyHash.composite(issuer, type + "\n" + value);
        Set<PendingInvitation> candidates = invitations.get(hash);
        if (candidates == null) return false;
        for (PendingInvitation item : candidates) {
            if (issuer.equals(item.issuer()) && type.equals(item.type()) && value.equals(item.value())) return true;
        }
        return false;
    }

    private static String canonicalHash(String value) throws SQLException {
        if (value == null || value.length() != 64) throw new SQLException("Invalid OIDC snapshot hash");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                throw new SQLException("Invalid OIDC snapshot hash");
            }
        }
        return value;
    }
}
