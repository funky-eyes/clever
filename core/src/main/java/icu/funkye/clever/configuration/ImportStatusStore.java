package icu.funkye.clever.configuration;

import java.util.Optional;

public interface ImportStatusStore {
    void upsert(ImportStatusRecord status) throws Exception;

    Optional<ImportStatusRecord> get(String importId) throws Exception;

    int deleteCompletedOlderThan(long completedBefore) throws Exception;
}
