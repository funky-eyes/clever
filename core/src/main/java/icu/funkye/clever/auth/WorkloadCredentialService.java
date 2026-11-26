package icu.funkye.clever.auth;

import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Issues and verifies high-entropy workload bearer credentials without persisting plaintext secrets. */
public final class WorkloadCredentialService {
    public static final String TOKEN_PREFIX = "cwk_";
    private static final int SECRET_BYTES = 32;
    private static final int MAX_TOKEN_CHARS = 256;
    private final WorkloadStore workloads;
    private final WorkloadCredentialStore credentials;
    private final SecureRandom random;

    public WorkloadCredentialService(WorkloadStore workloads, WorkloadCredentialStore credentials) {
        this(workloads, credentials, new SecureRandom());
    }

    WorkloadCredentialService(WorkloadStore workloads, WorkloadCredentialStore credentials, SecureRandom random) {
        this.workloads = java.util.Objects.requireNonNull(workloads, "workloads");
        this.credentials = java.util.Objects.requireNonNull(credentials, "credentials");
        this.random = java.util.Objects.requireNonNull(random, "random");
    }

    public IssuedCredential issue(String workloadId, String name, Duration ttl, long nowEpochSecond) throws Exception {
        return issue(workloadId, name, ttl, nowEpochSecond, null);
    }

    /** Both the management view and the credential transaction must use the same authoritative store. */
    public boolean supportsVersionedIssuance(WorkloadStore managementWorkloads) {
        return managementWorkloads == workloads
                && credentials instanceof JdbcWorkloadCredentialStore jdbc
                && jdbc.sharesAuthoritativeDataSource(workloads);
    }

    public IssuedCredential issue(
            String workloadId, String name, Duration ttl, long nowEpochSecond, Long expectedVersion) throws Exception {
        if (expectedVersion != null && !supportsVersionedIssuance(workloads))
            throw new UnsupportedOperationException("Versioned credential issuance unavailable");
        if (ttl == null || ttl.isZero() || ttl.isNegative())
            throw new IllegalArgumentException("credential ttl must be positive");
        WorkloadRecord workload = workloads.get(workloadId).orElse(null);
        if (workload == null || !workload.enabled()) {
            if (expectedVersion != null) throw new IllegalStateException("Workload changed or is disabled");
            throw new IllegalArgumentException(workload == null ? "workload not found" : "workload is disabled");
        }
        if (expectedVersion != null && workload.version() != expectedVersion)
            throw new IllegalStateException("Workload changed or is disabled");
        String credentialName = required(name, "credential name");
        long expiresAt;
        try {
            expiresAt = Math.addExact(nowEpochSecond, ttl.toSeconds());
        } catch (ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:61", e);
            throw new IllegalArgumentException("credential lifetime overflow", e);
        }
        if (expiresAt <= nowEpochSecond) throw new IllegalArgumentException("credential ttl is too small");

        byte[] secret = new byte[SECRET_BYTES];
        random.nextBytes(secret);
        String id = UUID.randomUUID().toString();
        String encodedSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        WorkloadCredentialRecord record = new WorkloadCredentialRecord(
                id, workload.id(), credentialName, sha256Hex(secret), nowEpochSecond, expiresAt, null);
        if (expectedVersion == null) credentials.create(record);
        else credentials.createAtWorkloadVersion(record, expectedVersion);
        return new IssuedCredential(TOKEN_PREFIX + id + "." + encodedSecret, Metadata.from(record));
    }

    public WorkloadRecord authenticate(String token, long nowEpochSecond) throws AuthenticationException {
        ParsedToken parsed = parse(token);
        byte[] presentedHash = sha256(parsed.secret());
        WorkloadCredentialRecord record;
        try {
            record = credentials.find(parsed.id()).orElse(null);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:85", e);
            throw new AuthenticationStoreUnavailableException("Workload credential catalog unavailable");
        }
        if (record == null
                || !constantTimeHash(record.secretHash(), presentedHash)
                || !record.activeAt(nowEpochSecond)) {
            throw new AuthenticationException("Invalid workload credential");
        }
        try {
            WorkloadRecord workload = workloads.get(record.workloadId()).orElse(null);
            if (workload == null || !workload.enabled())
                throw new AuthenticationException("Invalid workload credential");
            return workload;
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:100", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:104", e);
            throw new AuthenticationStoreUnavailableException("Workload identity catalog unavailable");
        }
    }

    public List<Metadata> list(String workloadId) throws Exception {
        return credentials.list(workloadId).stream().map(Metadata::from).toList();
    }

    public boolean revoke(String workloadId, String credentialId, long revokedAt) throws Exception {
        return credentials.revoke(credentialId, workloadId, revokedAt);
    }

    private static ParsedToken parse(String token) throws AuthenticationException {
        if (token == null || token.length() > MAX_TOKEN_CHARS || !token.startsWith(TOKEN_PREFIX)) {
            throw new AuthenticationException("Invalid workload credential");
        }
        int separator = token.indexOf('.', TOKEN_PREFIX.length());
        if (separator < 0 || separator == token.length() - 1)
            throw new AuthenticationException("Invalid workload credential");
        String id = token.substring(TOKEN_PREFIX.length(), separator);
        String encodedSecret = token.substring(separator + 1);
        if (id.isBlank() || id.length() > 64 || encodedSecret.length() > 64) {
            throw new AuthenticationException("Invalid workload credential");
        }
        try {
            byte[] secret = Base64.getUrlDecoder().decode(encodedSecret);
            if (secret.length != SECRET_BYTES
                    || !Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(secret)
                            .equals(encodedSecret)) {
                throw new AuthenticationException("Invalid workload credential");
            }
            return new ParsedToken(id, secret);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:141", e);
            throw new AuthenticationException("Invalid workload credential");
        }
    }

    private static boolean constantTimeHash(String expectedHex, byte[] presentedHash) {
        try {
            byte[] expected = HexFormat.of().parseHex(expectedHex);
            return expected.length == presentedHash.length && MessageDigest.isEqual(expected, presentedHash);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:152", e);
            return false;
        }
    }

    private static String sha256Hex(byte[] value) {
        return HexFormat.of().formatHex(sha256(value));
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadCredentialService.java:166", e);
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        return value.trim();
    }

    private record ParsedToken(String id, byte[] secret) {}

    public record IssuedCredential(String token, Metadata credential) {}

    /** Non-secret management projection. */
    public record Metadata(String id, String workloadId, String name, long issuedAt, long expiresAt, Long revokedAt) {
        static Metadata from(WorkloadCredentialRecord record) {
            return new Metadata(
                    record.id(),
                    record.workloadId(),
                    record.name(),
                    record.issuedAt(),
                    record.expiresAt(),
                    record.revokedAt());
        }
    }
}
