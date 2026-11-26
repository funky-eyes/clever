package icu.funkye.clever.auth;

public final class AuthenticationException extends Exception {
    private final boolean oidcSnapshotTransition;

    public AuthenticationException(String message) {
        this(message, false);
    }

    private AuthenticationException(String message, boolean oidcSnapshotTransition) {
        super(message);
        this.oidcSnapshotTransition = oidcSnapshotTransition;
    }

    /** The verified identity needs an OIDC provisioning or invitation transaction outside this snapshot. */
    public static AuthenticationException oidcSnapshotTransition() {
        return new AuthenticationException("OIDC identity requires provisioning or invitation processing", true);
    }

    public boolean isOidcSnapshotTransition() {
        return oidcSnapshotTransition;
    }
}
