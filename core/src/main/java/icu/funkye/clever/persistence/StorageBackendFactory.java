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
    private static final String GRAAL_IMAGE_CODE_PROPERTY = "org.graalvm.nativeimage.imagecode";
    private static final String GRAAL_RUNTIME_IMAGE_CODE = "runtime";
    private static final String MYSQL_DISABLE_ABANDONED_CONNECTION_CLEANUP_PROPERTY =
            "com.mysql.cj.disableAbandonedConnectionCleanup";

    private StorageBackendFactory() {}

    public static StorageBackend open(CleverConfig config, SecretCipher secretCipher) throws Exception {
        return open(config, secretCipher, PlatformRuntimeMetrics.disabled());
    }

    public static StorageBackend open(CleverConfig config, SecretCipher secretCipher, PlatformRuntimeMetrics metrics)
            throws Exception {
        configureNativeMysqlRuntime();
        String requested = config.storageBackend().trim().toLowerCase(Locale.ROOT);
        Map<String, StorageBackendProvider> providers = providers();
        StorageBackendProvider provider = providers.get(requested);
        if (provider == null) {
            throw new IllegalArgumentException("Unsupported CLEVER_STORAGE_BACKEND: " + requested
                    + ". Available backends: " + String.join(", ", providers.keySet()));
        }
        return provider.open(config, secretCipher, metrics == null ? PlatformRuntimeMetrics.disabled() : metrics);
    }

    static void configureNativeMysqlRuntime() {
        if (!GRAAL_RUNTIME_IMAGE_CODE.equals(System.getProperty(GRAAL_IMAGE_CODE_PROPERTY))) {
            return;
        }
        String configured = System.getProperty(MYSQL_DISABLE_ABANDONED_CONNECTION_CLEANUP_PROPERTY);
        if (configured == null) {
            System.setProperty(MYSQL_DISABLE_ABANDONED_CONNECTION_CLEANUP_PROPERTY, "true");
            return;
        }
        if (!Boolean.parseBoolean(configured)) {
            throw new IllegalStateException("Native Image requires -D"
                    + MYSQL_DISABLE_ABANDONED_CONNECTION_CLEANUP_PROPERTY
                    + "=true because the Connector/J cleanup thread performs an unsupported classpath-root lookup");
        }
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
                    + previous.getClass().getName() + " and "
                    + provider.getClass().getName());
        }
    }
}
