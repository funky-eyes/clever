package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Encodes only Clever-authoritative identity state for downstream propagation.
 *
 * <p>Inbound request headers and caller-provided MCP identity metadata are never an input to this codec. This is
 * deliberate: callers cannot manufacture an authenticated user, workload, or delegation chain.</p>
 */
public final class IdentityPropagationCodec {
    public static final String META_KEY = "io.clever/identity";
    public static final int MAX_HEADER_VALUE_BYTES = 8 * 1024;

    private IdentityPropagationCodec() {}

    public enum HeaderMode {
        NONE,
        CLEVER,
        FORWARDED_COMPATIBILITY,
        BOTH
    }

    /** Returns immutable outbound identity headers. Anonymous principals return no identity headers. */
    public static Map<String, String> headers(Principal principal, HeaderMode mode, String resourceTeamId) {
        if (principal == null || (principal.userIdentity() == null && principal.workloadIdentity() == null))
            return Map.of();
        HeaderMode effectiveMode = mode == null ? HeaderMode.NONE : mode;
        if (effectiveMode == HeaderMode.NONE) return Map.of();
        UserIdentity user = principal.userIdentity();
        WorkloadIdentity workload = principal.workloadIdentity();
        String teamIds = encodedTeams(principal);
        String currentTeam = authorizedTeam(principal, resourceTeamId);

        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        if (effectiveMode == HeaderMode.CLEVER || effectiveMode == HeaderMode.BOTH) {
            put(
                    result,
                    "X-Clever-Credential-Type",
                    principal.credentialType().name().toLowerCase(Locale.ROOT));
            putOptional(result, "X-Clever-Identity-Teams", teamIds);
            putOptional(result, "X-Clever-Identity-Team-Id", currentTeam);
            if (user != null) {
                put(result, "X-Clever-User-Id", user.id());
                putOptional(result, "X-Clever-User-Name", user.username());
                putOptional(result, "X-Clever-User-Email", user.email());
                putOptional(result, "X-Clever-User-Teams", teamIds);
                putOptional(result, "X-Clever-User-Team-Id", currentTeam);
            }
            if (workload != null) {
                put(result, "X-Clever-Workload-Id", workload.id());
                put(result, "X-Clever-Workload-Kind", workload.kind().name().toLowerCase(Locale.ROOT));
                putOptional(result, "X-Clever-Workload-Name", workload.name());
                putOptional(result, "X-Clever-Workload-Teams", teamIds);
                putOptional(result, "X-Clever-Workload-Team-Id", currentTeam);
            }
        }
        if ((effectiveMode == HeaderMode.FORWARDED_COMPATIBILITY || effectiveMode == HeaderMode.BOTH) && user != null) {
            put(result, "X-Forwarded-User-Id", user.id());
            putOptional(result, "X-Forwarded-User-Email", user.email());
            putOptional(result, "X-Forwarded-User-Teams", teamIds);
            putOptional(result, "X-Forwarded-User-Team-Id", currentTeam);
        }
        return Map.copyOf(result);
    }

    /** Adds the Clever MCP identity extension to the existing per-request _meta object. */
    public static void applyMcpMeta(ObjectNode meta, Principal principal, String resourceTeamId) {
        if (meta == null) throw new IllegalArgumentException("MCP _meta object is required");
        // Always clear caller-provided data first. A disabled propagation policy must not accidentally become
        // passthrough.
        meta.remove(META_KEY);
        if (principal == null || (principal.userIdentity() == null && principal.workloadIdentity() == null)) return;

        ObjectNode identity = meta.putObject(META_KEY);
        identity.put("credentialType", principal.credentialType().name().toLowerCase(Locale.ROOT));
        if (principal.userIdentity() != null) {
            UserIdentity user = principal.userIdentity();
            ObjectNode encodedUser = identity.putObject("user");
            encodedUser.put("id", user.id());
            putOptional(encodedUser, "username", user.username());
            putOptional(encodedUser, "email", user.email());
            putOptional(encodedUser, "displayName", user.displayName());
        }
        if (principal.workloadIdentity() != null) {
            WorkloadIdentity workload = principal.workloadIdentity();
            ObjectNode encodedWorkload = identity.putObject("workload");
            encodedWorkload.put("id", workload.id());
            encodedWorkload.put("kind", workload.kind().name().toLowerCase(Locale.ROOT));
            putOptional(encodedWorkload, "name", workload.name());
        }
        identity.put("delegated", principal.delegatedWorkload());
        if (principal.teams() == null) {
            identity.put("teamScope", "all");
        } else {
            identity.put("teamScope", "restricted");
            ArrayNode teams = identity.putArray("teamIds");
            sortedTeams(principal).forEach(teams::add);
        }
        String currentTeam = authorizedTeam(principal, resourceTeamId);
        if (currentTeam != null) identity.put("teamId", currentTeam);
    }

    /** All names generated by Clever and therefore reserved against caller passthrough or static spoofing. */
    public static boolean reservedHeader(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("x-clever-user-")
                || lower.startsWith("x-clever-workload-")
                || lower.startsWith("x-clever-identity-")
                || lower.equals("x-clever-credential-type")
                || lower.startsWith("x-forwarded-user-");
    }

    private static String authorizedTeam(Principal principal, String resourceTeamId) {
        String team = safeOptional(resourceTeamId, "resource team id");
        if (team == null) return null;
        return principal.teams() == null || principal.teams().contains(team) ? team : null;
    }

    private static String encodedTeams(Principal principal) {
        if (principal.teams() == null) return "*";
        if (principal.teams().isEmpty()) return null;
        String value = String.join(",", sortedTeams(principal));
        requireHeaderValue(value, "team ids");
        return value;
    }

    private static List<String> sortedTeams(Principal principal) {
        List<String> teams = new ArrayList<>(principal.teams());
        teams.replaceAll(team -> requireHeaderValue(team, "team id"));
        teams.sort(Comparator.naturalOrder());
        return List.copyOf(teams);
    }

    private static void put(Map<String, String> target, String name, String value) {
        target.put(name, requireHeaderValue(value, name));
    }

    private static void putOptional(Map<String, String> target, String name, String value) {
        String safe = safeOptional(value, name);
        if (safe != null) target.put(name, safe);
    }

    private static void putOptional(ObjectNode target, String name, String value) {
        if (value != null && !value.isBlank()) target.put(name, value);
    }

    private static String safeOptional(String value, String label) {
        if (value == null || value.isBlank()) return null;
        return requireHeaderValue(value.trim(), label);
    }

    private static String requireHeaderValue(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_VALUE_BYTES) {
            throw new IllegalArgumentException(label + " exceeds identity propagation header limit");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == 0 || Character.isISOControl(ch)) {
                throw new IllegalArgumentException(label + " contains an unsafe header character");
            }
        }
        return value;
    }
}
