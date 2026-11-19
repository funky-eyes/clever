package icu.funkye.clever.persistence;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.security.SecretCipher;

/** SPI for durable-storage adapters. Third-party providers may be discovered through ServiceLoader. */
public interface StorageBackendProvider {
    String type();

    StorageBackend open(CleverConfig config, SecretCipher secretCipher) throws Exception;

    /** Optional observability-aware open path. Existing third-party providers remain source/binary compatible. */
    default StorageBackend open(CleverConfig config, SecretCipher secretCipher, PlatformRuntimeMetrics metrics)
            throws Exception {
        return open(config, secretCipher);
    }
}
