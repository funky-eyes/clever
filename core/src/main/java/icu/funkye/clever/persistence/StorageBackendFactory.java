package icu.funkye.clever.persistence;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.security.SecretCipher;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/** Resolves built-in and externally supplied storage providers without coupling services to an implementation. */
public final class StorageBackendFactory {
    private StorageBackendFactory() {
    }

    public static StorageBackend open(CleverConfig config, SecretCipher secretCipher) throws Exception {
        return open(config, secretCipher, PlatformRuntimeMetrics.disabled());
    }

    public static StorageBackend open(CleverConfig config, SecretCipher secretCipher, PlatformRuntimeMetrics metrics)
            throws Exception {
        String requested = config.storageBackend().trim().toLowerCase(Locale.ROOT);
        Map<String, StorageBackendProvider> providers = providers();
        StorageBackendProvider provider = providers.get(requested);
        if (provider == null) {
            throw new IllegalArgumentException("Unsupported CLEVER_STORAGE_BACKEND: " + requested
                    + ". Available backends: " + String.join(", ", providers.keySet()));
        }
        return provider.open(config, secretCipher, metrics == null ? PlatformRuntimeMetrics.disabled() : metrics);
    }

    static Map<String, StorageBackendProvider> providers() {
        LinkedHashMap<String, StorageBackendProvider> providers = new LinkedHashMap<>();
        register(providers, new JdbcStorageBackendProvider());
        for (StorageBackendProvider provider : ServiceLoader.load(StorageBackendProvider.class)) {
            register(providers, provider);
        }
        return Map.copyOf(providers);
    }

    private static void register(Map<String, StorageBackendProvider> providers, StorageBackendProvider provider) {
        String type = provider.type().trim().toLowerCase(Locale.ROOT);
        if (type.isBlank()) throw new IllegalStateException("StorageBackendProvider returned a blank type");
        StorageBackendProvider previous = providers.putIfAbsent(type, provider);
        if (previous != null && previous.getClass() != provider.getClass()) {
            throw new IllegalStateException("Duplicate storage backend provider type '" + type + "': "
                    + previous.getClass().getName() + " and " + provider.getClass().getName());
        }
    }
}
