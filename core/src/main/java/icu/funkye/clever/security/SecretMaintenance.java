package icu.funkye.clever.security;

import java.util.List;

/** Optional storage capability for explicit secret rotation maintenance. */
public interface SecretMaintenance {
    String currentKeyId();

    List<String> readableKeyIds();

    long staleSecretCount() throws Exception;

    boolean migrationComplete() throws Exception;

    long verifyDecryptableCount() throws Exception;

    ReencryptSummary reencrypt(int maxRowsPerColumn) throws Exception;

    WriteFenceResult widenWriteFenceToConfiguredKeyring() throws Exception;

    WriteFenceResult narrowWriteFenceToCurrent() throws Exception;

    record ReencryptSummary(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {
        public ReencryptSummary {
            if (staleBefore < 0 || scanned < 0 || reencrypted < 0 || conflicts < 0 || staleAfter < 0) {
                throw new IllegalArgumentException("Secret re-encryption counters must be non-negative");
            }
        }

        public boolean complete() {
            return staleAfter == 0;
        }
    }

    /**
     * Result of an explicitly requested database write-fence transition.
     * retirementReady is true only after current-only constraints are installed and a post-fence integrity audit passes.
     */
    record WriteFenceResult(
            String mode,
            List<String> allowedKeyIds,
            boolean legacyV1Allowed,
            int protectedColumns,
            long encryptedValuesChecked,
            boolean retirementReady) {
        public WriteFenceResult {
            if (mode == null || mode.isBlank()) throw new IllegalArgumentException("mode is required");
            allowedKeyIds = List.copyOf(allowedKeyIds);
            if (protectedColumns < 0 || encryptedValuesChecked < 0) {
                throw new IllegalArgumentException("Write-fence counters must be non-negative");
            }
        }
    }
}
