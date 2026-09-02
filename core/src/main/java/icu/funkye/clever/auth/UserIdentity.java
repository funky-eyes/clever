package icu.funkye.clever.auth;

/**
 * Authoritative user identity attached to an authenticated {@link Principal}.
 *
 * <p>The values in this record come from Clever's identity store after authentication. They are
 * intentionally separate from inbound headers and untrusted IdP authorization claims so downstream
 * identity propagation can never turn caller-controlled metadata into an authenticated identity.</p>
 */
public record UserIdentity(
        String id,
        String username,
        String email,
        String displayName) {

    public UserIdentity {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("user identity id is required");
        id = id.trim();
        username = normalize(username);
        email = normalize(email);
        displayName = normalize(displayName);
    }

    public static UserIdentity from(UserRecord user) {
        if (user == null) throw new IllegalArgumentException("user is required");
        return new UserIdentity(user.id(), user.username(), user.email(), user.displayName());
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
