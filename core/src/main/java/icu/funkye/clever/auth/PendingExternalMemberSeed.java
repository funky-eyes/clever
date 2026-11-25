package icu.funkye.clever.auth;

import java.net.URI;
import java.util.Locale;

/** Administrator-provisioned external identity that becomes a Team member after trusted OIDC verification. */
public record PendingExternalMemberSeed(String issuer, String subject, String verifiedEmail, String role) {
    public PendingExternalMemberSeed {
        issuer = normalizeIssuer(issuer);
        subject = normalizeSubject(subject);
        verifiedEmail = normalizeEmail(verifiedEmail);
        if ((subject == null) == (verifiedEmail == null)) {
            throw new IllegalArgumentException("Exactly one of subject or verified_email is required");
        }
        role = normalizeRole(role);
        RoleCatalog.RoleDefinition definition = RoleCatalog.require(role);
        if (definition.scope() != RoleCatalog.Scope.TEAM) {
            throw new IllegalArgumentException("Pending external member role must be team-scoped: " + role);
        }
    }

    public String matchType() {
        return subject != null ? "subject" : "verified_email";
    }

    public String matchValue() {
        return subject != null ? subject : verifiedEmail;
    }

    private static String normalizeIssuer(String value) {
        if (value == null || value.isBlank() || value.length() > 1024) {
            throw new IllegalArgumentException("issuer is required and must not exceed 1024 characters");
        }
        String issuer = value.trim();
        URI uri;
        try {
            uri = URI.create(issuer);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PendingExternalMemberSeed.java:38", e);
            throw new IllegalArgumentException("issuer must be an absolute HTTPS URI", e);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getFragment() != null
                || uri.getRawQuery() != null) {
            throw new IllegalArgumentException(
                    "issuer must be an absolute HTTPS URI without userinfo, query, or fragment");
        }
        return issuer;
    }

    private static String normalizeSubject(String value) {
        if (value == null) return null;
        if (value.isBlank() || value.length() > 1024) {
            throw new IllegalArgumentException("subject must not be blank or exceed 1024 characters");
        }
        return value;
    }

    private static String normalizeEmail(String value) {
        if (value == null) return null;
        String email = value.trim().toLowerCase(Locale.ROOT);
        if (email.isBlank() || email.length() > 512 || !email.contains("@")) {
            throw new IllegalArgumentException(
                    "verified_email must be a valid email address not exceeding 512 characters");
        }
        return email;
    }

    private static String normalizeRole(String value) {
        if (value == null || value.isBlank() || "member".equalsIgnoreCase(value)) return "viewer";
        if ("owner".equalsIgnoreCase(value)) return "team_admin";
        return value.trim().toLowerCase(Locale.ROOT);
    }
}
