package icu.funkye.clever.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public record CleverConfig(
        String host,
        int tcpPort,
        int http3Port,
        int workerThreads,
        int maxRequestBytes,
        String mcpProtocolVersion,
        Optional<Path> tlsCert,
        Optional<Path> tlsKey,
        boolean http3Enabled,
        boolean h2cEnabled,
        Set<String> allowedOrigins,
        Set<String> allowedHosts,
        Optional<String> quicTokenSecret,
        Duration quicTokenTtl,
        String storageBackend,
        String databaseDialect,
        String databaseUrl,
        String databaseUser,
        String databasePassword,
        int databaseMaxPoolSize,
        Duration upstreamConnectTimeout,
        Duration upstreamRequestTimeout,
        int upstreamMaxResponseBytes,
        Duration oauthRequestTimeout,
        int oauthMaxResponseBytes,
        int oauthMaxRetries,
        Duration oauthStateTtl,
        Duration oauthRefreshSkew,
        boolean oauthDiscoveryEnabled,
        boolean oauthProtectedResourceMetadataEnabled,
        Duration oauthProtectedResourceMetadataCacheTtl,
        Duration oauthTokenExchangeNegativeTtl,
        int oauthTokenExchangeMaxCacheEntries,
        Optional<String> oauthClientMetadataBaseUrl,
        boolean dcrEnabled,
        boolean dcrAutoRegisterOnMissingCredentials,
        List<String> dcrDefaultScopes,
        Set<String> dcrAllowedIssuers,
        String dcrTokenEndpointAuthMethod,
        boolean dcrRequestRefreshTokenWhenUnsupported,
        Duration dcrMetadataCacheTtl,
        String dcrClientNameTemplate,
        Set<String> upstreamAllowedPrivateHosts,
        boolean upstreamAllowPrivateNetworks,
        Optional<String> encryptionKey,
        Optional<String> exportSecret,
        Optional<String> managementBootstrapToken,
        Optional<String> jwtSecret,
        boolean authRequired,
        Duration sessionTtl,
        Optional<String> bootstrapAdminUsername,
        Optional<String> bootstrapAdminEmail,
        Optional<String> bootstrapAdminPassword,
        boolean catalogEnabled,
        Path catalogFile,
        Set<String> rootAllowedSchemes,
        boolean rootAllowFileScheme,
        Set<String> rootAllowedFilePrefixes,
        List<String> defaultRoots,
        Optional<String> oidcIssuer,
        Optional<String> oidcAudience,
        Optional<String> oidcJwksUri,
        Set<String> oidcAllowedJwksHosts,
        boolean oidcJitProvisioning,
        Duration oidcJwksCacheTtl,
        boolean oidcAllowHttp,
        int maxSubscriptions,
        Duration subscriptionPollInterval,
        Duration subscriptionHeartbeatInterval,
        Duration subscriptionMaxLifetime,
        Duration notificationJournalRetention,
        Duration taskPollLease,
        boolean tcpTlsEnabled) {

    /** Preserves the pre-existing constructor and its certificate-driven TCP TLS default. */
    public CleverConfig(
            String host,
            int tcpPort,
            int http3Port,
            int workerThreads,
            int maxRequestBytes,
            String mcpProtocolVersion,
            Optional<Path> tlsCert,
            Optional<Path> tlsKey,
            boolean http3Enabled,
            boolean h2cEnabled,
            Set<String> allowedOrigins,
            Set<String> allowedHosts,
            Optional<String> quicTokenSecret,
            Duration quicTokenTtl,
            String storageBackend,
            String databaseDialect,
            String databaseUrl,
            String databaseUser,
            String databasePassword,
            int databaseMaxPoolSize,
            Duration upstreamConnectTimeout,
            Duration upstreamRequestTimeout,
            int upstreamMaxResponseBytes,
            Duration oauthRequestTimeout,
            int oauthMaxResponseBytes,
            int oauthMaxRetries,
            Duration oauthStateTtl,
            Duration oauthRefreshSkew,
            boolean oauthDiscoveryEnabled,
            boolean oauthProtectedResourceMetadataEnabled,
            Duration oauthProtectedResourceMetadataCacheTtl,
            Duration oauthTokenExchangeNegativeTtl,
            int oauthTokenExchangeMaxCacheEntries,
            Optional<String> oauthClientMetadataBaseUrl,
            boolean dcrEnabled,
            boolean dcrAutoRegisterOnMissingCredentials,
            List<String> dcrDefaultScopes,
            Set<String> dcrAllowedIssuers,
            String dcrTokenEndpointAuthMethod,
            boolean dcrRequestRefreshTokenWhenUnsupported,
            Duration dcrMetadataCacheTtl,
            String dcrClientNameTemplate,
            Set<String> upstreamAllowedPrivateHosts,
            boolean upstreamAllowPrivateNetworks,
            Optional<String> encryptionKey,
            Optional<String> exportSecret,
            Optional<String> managementBootstrapToken,
            Optional<String> jwtSecret,
            boolean authRequired,
            Duration sessionTtl,
            Optional<String> bootstrapAdminUsername,
            Optional<String> bootstrapAdminEmail,
            Optional<String> bootstrapAdminPassword,
            boolean catalogEnabled,
            Path catalogFile,
            Set<String> rootAllowedSchemes,
            boolean rootAllowFileScheme,
            Set<String> rootAllowedFilePrefixes,
            List<String> defaultRoots,
            Optional<String> oidcIssuer,
            Optional<String> oidcAudience,
            Optional<String> oidcJwksUri,
            Set<String> oidcAllowedJwksHosts,
            boolean oidcJitProvisioning,
            Duration oidcJwksCacheTtl,
            boolean oidcAllowHttp,
            int maxSubscriptions,
            Duration subscriptionPollInterval,
            Duration subscriptionHeartbeatInterval,
            Duration subscriptionMaxLifetime,
            Duration notificationJournalRetention,
            Duration taskPollLease) {
        this(
                host,
                tcpPort,
                http3Port,
                workerThreads,
                maxRequestBytes,
                mcpProtocolVersion,
                tlsCert,
                tlsKey,
                http3Enabled,
                h2cEnabled,
                allowedOrigins,
                allowedHosts,
                quicTokenSecret,
                quicTokenTtl,
                storageBackend,
                databaseDialect,
                databaseUrl,
                databaseUser,
                databasePassword,
                databaseMaxPoolSize,
                upstreamConnectTimeout,
                upstreamRequestTimeout,
                upstreamMaxResponseBytes,
                oauthRequestTimeout,
                oauthMaxResponseBytes,
                oauthMaxRetries,
                oauthStateTtl,
                oauthRefreshSkew,
                oauthDiscoveryEnabled,
                oauthProtectedResourceMetadataEnabled,
                oauthProtectedResourceMetadataCacheTtl,
                oauthTokenExchangeNegativeTtl,
                oauthTokenExchangeMaxCacheEntries,
                oauthClientMetadataBaseUrl,
                dcrEnabled,
                dcrAutoRegisterOnMissingCredentials,
                dcrDefaultScopes,
                dcrAllowedIssuers,
                dcrTokenEndpointAuthMethod,
                dcrRequestRefreshTokenWhenUnsupported,
                dcrMetadataCacheTtl,
                dcrClientNameTemplate,
                upstreamAllowedPrivateHosts,
                upstreamAllowPrivateNetworks,
                encryptionKey,
                exportSecret,
                managementBootstrapToken,
                jwtSecret,
                authRequired,
                sessionTtl,
                bootstrapAdminUsername,
                bootstrapAdminEmail,
                bootstrapAdminPassword,
                catalogEnabled,
                catalogFile,
                rootAllowedSchemes,
                rootAllowFileScheme,
                rootAllowedFilePrefixes,
                defaultRoots,
                oidcIssuer,
                oidcAudience,
                oidcJwksUri,
                oidcAllowedJwksHosts,
                oidcJitProvisioning,
                oidcJwksCacheTtl,
                oidcAllowHttp,
                maxSubscriptions,
                subscriptionPollInterval,
                subscriptionHeartbeatInterval,
                subscriptionMaxLifetime,
                notificationJournalRetention,
                taskPollLease,
                tlsCert != null && tlsKey != null && tlsCert.isPresent() && tlsKey.isPresent());
    }

    public CleverConfig {
        allowedOrigins = Set.copyOf(allowedOrigins);
        allowedHosts = Set.copyOf(allowedHosts);
        oauthClientMetadataBaseUrl = oauthClientMetadataBaseUrl == null
                ? Optional.empty()
                : oauthClientMetadataBaseUrl.map(CleverConfig::validateClientMetadataBaseUrl);
        dcrDefaultScopes = List.copyOf(dcrDefaultScopes);
        dcrAllowedIssuers = Set.copyOf(dcrAllowedIssuers);
        upstreamAllowedPrivateHosts = Set.copyOf(upstreamAllowedPrivateHosts);
        rootAllowedSchemes = Set.copyOf(rootAllowedSchemes);
        rootAllowedFilePrefixes = Set.copyOf(rootAllowedFilePrefixes);
        defaultRoots = List.copyOf(defaultRoots);
        oidcAllowedJwksHosts = Set.copyOf(oidcAllowedJwksHosts);
        if (tcpTlsEnabled && (tlsCert.isEmpty() || tlsKey.isEmpty())) {
            throw new IllegalArgumentException("TCP TLS requires CLEVER_TLS_CERT and CLEVER_TLS_KEY");
        }
        if (storageBackend == null || storageBackend.isBlank()) {
            throw new IllegalArgumentException("storageBackend must not be blank");
        }
        if (databaseDialect == null || databaseDialect.isBlank()) {
            throw new IllegalArgumentException("databaseDialect must not be blank");
        }
        if (oidcIssuer.isPresent() != oidcAudience.isPresent()) {
            throw new IllegalArgumentException(
                    "CLEVER_OIDC_ISSUER and CLEVER_OIDC_AUDIENCE must be configured together");
        }
        validateUpstreamTimeouts(upstreamConnectTimeout, upstreamRequestTimeout);
        if (upstreamMaxResponseBytes <= 0) {
            throw new IllegalArgumentException("upstreamMaxResponseBytes must be positive");
        }
        if (oauthRequestTimeout.isNegative() || oauthRequestTimeout.isZero()) {
            throw new IllegalArgumentException("oauthRequestTimeout must be positive");
        }
        if (oauthMaxResponseBytes <= 0) {
            throw new IllegalArgumentException("oauthMaxResponseBytes must be positive");
        }
        if (oauthMaxRetries < 0 || oauthMaxRetries > 10) {
            throw new IllegalArgumentException("oauthMaxRetries must be between 0 and 10");
        }
        if (oauthStateTtl.isNegative() || oauthStateTtl.isZero()) {
            throw new IllegalArgumentException("oauthStateTtl must be positive");
        }
        if (oauthRefreshSkew.isNegative()) {
            throw new IllegalArgumentException("oauthRefreshSkew must not be negative");
        }
        if (oauthProtectedResourceMetadataCacheTtl.isNegative() || oauthProtectedResourceMetadataCacheTtl.isZero()) {
            throw new IllegalArgumentException("oauthProtectedResourceMetadataCacheTtl must be positive");
        }
        if (oauthTokenExchangeNegativeTtl.isNegative() || oauthTokenExchangeNegativeTtl.isZero()) {
            throw new IllegalArgumentException("oauthTokenExchangeNegativeTtl must be positive");
        }
        if (oauthTokenExchangeMaxCacheEntries <= 0) {
            throw new IllegalArgumentException("oauthTokenExchangeMaxCacheEntries must be positive");
        }
        if (dcrMetadataCacheTtl.isNegative() || dcrMetadataCacheTtl.isZero()) {
            throw new IllegalArgumentException("dcrMetadataCacheTtl must be positive");
        }
        if (dcrClientNameTemplate == null || dcrClientNameTemplate.isBlank()) {
            throw new IllegalArgumentException("dcrClientNameTemplate must not be blank");
        }
        String dcrAuthMethod = dcrTokenEndpointAuthMethod == null
                ? ""
                : dcrTokenEndpointAuthMethod.trim().toLowerCase(java.util.Locale.ROOT);
        if (!("client_secret_basic".equals(dcrAuthMethod)
                || "client_secret_post".equals(dcrAuthMethod)
                || "none".equals(dcrAuthMethod))) {
            throw new IllegalArgumentException(
                    "dcrTokenEndpointAuthMethod must be client_secret_basic, client_secret_post, or none");
        }
        dcrTokenEndpointAuthMethod = dcrAuthMethod;
        if (maxSubscriptions <= 0) {
            throw new IllegalArgumentException("maxSubscriptions must be positive");
        }
        if (subscriptionPollInterval.isNegative() || subscriptionPollInterval.isZero()) {
            throw new IllegalArgumentException("subscriptionPollInterval must be positive");
        }
        if (subscriptionHeartbeatInterval.isNegative() || subscriptionHeartbeatInterval.isZero()) {
            throw new IllegalArgumentException("subscriptionHeartbeatInterval must be positive");
        }
        if (subscriptionMaxLifetime.isNegative() || subscriptionMaxLifetime.isZero()) {
            throw new IllegalArgumentException("subscriptionMaxLifetime must be positive");
        }
        if (notificationJournalRetention.isNegative() || notificationJournalRetention.isZero()) {
            throw new IllegalArgumentException("notificationJournalRetention must be positive");
        }
        validateSubscriptionJournalRetention(subscriptionMaxLifetime, notificationJournalRetention);
        if (taskPollLease.isNegative() || taskPollLease.isZero()) {
            throw new IllegalArgumentException("taskPollLease must be positive");
        }
    }

    static void validateUpstreamTimeouts(Duration connectTimeout, Duration requestTimeout) {
        if (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()) {
            throw new IllegalArgumentException("upstreamConnectTimeout must be positive");
        }
        if (requestTimeout == null || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("upstreamRequestTimeout must be positive");
        }
    }

    static void validateSubscriptionJournalRetention(
            Duration subscriptionMaxLifetime, Duration notificationJournalRetention) {
        if (notificationJournalRetention.compareTo(subscriptionMaxLifetime) < 0) {
            throw new IllegalArgumentException("notificationJournalRetention must be >= subscriptionMaxLifetime");
        }
    }

    public static CleverConfig fromSystem() {
        int processors = Runtime.getRuntime().availableProcessors();
        Optional<Path> cert = optionalPath("CLEVER_TLS_CERT");
        Optional<Path> key = optionalPath("CLEVER_TLS_KEY");
        boolean tlsConfigured = cert.isPresent() && key.isPresent();
        return new CleverConfig(
                value("CLEVER_HOST", "127.0.0.1"),
                intValue("CLEVER_PORT", 8080),
                intValue("CLEVER_HTTP3_PORT", 8443),
                intValue("CLEVER_WORKER_THREADS", Math.max(2, processors * 2)),
                intValue("CLEVER_MAX_REQUEST_BYTES", 8 * 1024 * 1024),
                "2026-07-28",
                cert,
                key,
                boolValue("CLEVER_HTTP3_ENABLED", tlsConfigured),
                boolValue("CLEVER_H2C_ENABLED", true),
                csv("CLEVER_ALLOWED_ORIGINS"),
                csv("CLEVER_ALLOWED_HOSTS"),
                optionalValue("CLEVER_QUIC_TOKEN_SECRET"),
                Duration.ofSeconds(intValue("CLEVER_QUIC_TOKEN_TTL_SECONDS", 60)),
                value("CLEVER_STORAGE_BACKEND", "jdbc"),
                value("CLEVER_DB_DIALECT", "auto"),
                // Keep the zero-config development database in MySQL compatibility mode because MySQL is
                // the production acceptance target for this release. This catches more MySQL portability
                // mistakes during local development without making H2 a production storage requirement.
                value("CLEVER_DB_URL", "jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE"),
                value("CLEVER_DB_USER", "sa"),
                value("CLEVER_DB_PASSWORD", ""),
                intValue("CLEVER_DB_MAX_POOL_SIZE", Math.min(32, Math.max(4, processors * 2))),
                Duration.ofMillis(intValue("CLEVER_UPSTREAM_CONNECT_TIMEOUT_MS", 5_000)),
                Duration.ofMillis(intValue("CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS", 60_000)),
                intValue("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES", 16 * 1024 * 1024),
                Duration.ofMillis(intValue("CLEVER_OAUTH_REQUEST_TIMEOUT_MS", 30_000)),
                intValue("CLEVER_OAUTH_MAX_RESPONSE_BYTES", 1024 * 1024),
                intValue("CLEVER_OAUTH_MAX_RETRIES", 3),
                Duration.ofSeconds(intValue("CLEVER_OAUTH_STATE_TTL_SECONDS", 300)),
                Duration.ofSeconds(intValue("CLEVER_OAUTH_REFRESH_SKEW_SECONDS", 60)),
                boolValue("CLEVER_OAUTH_DISCOVERY_ENABLED", true),
                boolValue("CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED", true),
                Duration.ofSeconds(intValue("CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_CACHE_TTL_SECONDS", 300)),
                Duration.ofSeconds(intValue("CLEVER_OAUTH_TOKEN_EXCHANGE_NEGATIVE_TTL_SECONDS", 5)),
                intValue("CLEVER_OAUTH_TOKEN_EXCHANGE_MAX_CACHE_ENTRIES", 10_000),
                optionalValue("CLEVER_OAUTH_CLIENT_METADATA_BASE_URL"),
                boolValue("CLEVER_DCR_ENABLED", true),
                boolValue("CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS", true),
                csvList("CLEVER_DCR_DEFAULT_SCOPES", List.of("mcp:read")),
                csv("CLEVER_DCR_ALLOWED_ISSUERS"),
                value("CLEVER_DCR_TOKEN_ENDPOINT_AUTH_METHOD", "client_secret_basic"),
                boolValue("CLEVER_DCR_REQUEST_REFRESH_TOKEN_WHEN_UNSUPPORTED", false),
                Duration.ofSeconds(intValue("CLEVER_DCR_METADATA_CACHE_TTL_SECONDS", 3600)),
                value("CLEVER_DCR_CLIENT_NAME_TEMPLATE", "Clever ({gateway_name})"),
                csv("CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS"),
                boolValue("CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS", false),
                optionalValue("CLEVER_ENCRYPTION_KEY"),
                optionalSecret("CLEVER_EXPORT_SECRET"),
                optionalValue("CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"),
                optionalValue("CLEVER_JWT_SECRET"),
                boolValue("CLEVER_AUTH_REQUIRED", true),
                Duration.ofSeconds(intValue("CLEVER_SESSION_TTL_SECONDS", 8 * 60 * 60)),
                optionalValue("CLEVER_BOOTSTRAP_ADMIN_USERNAME"),
                optionalValue("CLEVER_BOOTSTRAP_ADMIN_EMAIL"),
                optionalSecret("CLEVER_BOOTSTRAP_ADMIN_PASSWORD"),
                boolValue("CLEVER_CATALOG_ENABLED", true),
                Path.of(value("CLEVER_CATALOG_FILE", "catalog.yaml")),
                csvAny("CLEVER_ROOT_ALLOWED_SCHEMES", "ROOT_ALLOWED_SCHEMES"),
                boolValueAny(false, "CLEVER_ROOT_ALLOW_FILE_SCHEME", "ROOT_ALLOW_FILE_SCHEME"),
                csvAny("CLEVER_ROOT_ALLOWED_FILE_PREFIXES", "ROOT_ALLOWED_FILE_PREFIXES"),
                List.copyOf(csvAny("CLEVER_DEFAULT_ROOTS", "DEFAULT_ROOTS")),
                optionalValue("CLEVER_OIDC_ISSUER"),
                optionalValue("CLEVER_OIDC_AUDIENCE"),
                optionalValue("CLEVER_OIDC_JWKS_URI"),
                csv("CLEVER_OIDC_ALLOWED_JWKS_HOSTS"),
                boolValue("CLEVER_OIDC_JIT_PROVISIONING", true),
                Duration.ofSeconds(intValue("CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS", 300)),
                boolValue("CLEVER_OIDC_ALLOW_HTTP", false),
                intValue("CLEVER_MAX_SUBSCRIPTIONS", 1024),
                Duration.ofMillis(intValue("CLEVER_SUBSCRIPTION_POLL_INTERVAL_MS", 500)),
                Duration.ofSeconds(intValue("CLEVER_SUBSCRIPTION_HEARTBEAT_SECONDS", 15)),
                Duration.ofSeconds(intValue("CLEVER_SUBSCRIPTION_MAX_LIFETIME_SECONDS", 30 * 60)),
                Duration.ofSeconds(intValue("CLEVER_NOTIFICATION_JOURNAL_RETENTION_SECONDS", 60 * 60)),
                Duration.ofMillis(intValue("CLEVER_TASK_POLL_LEASE_MS", 2_000)),
                boolValue("CLEVER_TCP_TLS_ENABLED", tlsConfigured));
    }

    public boolean tlsEnabled() {
        return tlsCert.isPresent() && tlsKey.isPresent();
    }

    /** Passphrase used for portable configuration envelopes; falls back to the at-rest key text. */
    public Optional<String> effectiveExportSecret() {
        return exportSecret.isPresent() ? exportSecret : encryptionKey;
    }

    private static String validateClientMetadataBaseUrl(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            String normalized = uri.toString();
            while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
            return normalized;
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "oauthClientMetadataBaseUrl must be an absolute HTTPS URL without query, userinfo, or fragment");
        }
    }

    private static String value(String key, String fallback) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static Optional<String> optionalValue(String key) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isBlank() ? Optional.empty() : Optional.of(v.trim());
    }

    private static Optional<String> optionalSecret(String key) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isEmpty() ? Optional.empty() : Optional.of(v);
    }

    private static int intValue(String key, int fallback) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }

    private static boolean boolValue(String key, boolean fallback) {
        return parseBooleanSetting(key, icu.funkye.clever.config.RuntimeSettings.getenv(key), fallback);
    }

    /**
     * Fail closed on operator typos. Boolean.parseBoolean("treu") silently
     * returns false, which can turn CLEVER_AUTH_REQUIRED=true into unauthenticated
     * access. Blank/unset values retain the existing documented default.
     */
    static boolean parseBooleanSetting(String key, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim();
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(key + " must be true or false");
    }

    private static Optional<Path> optionalPath(String key) {
        return optionalValue(key).map(Path::of);
    }

    private static boolean boolValueAny(boolean fallback, String... keys) {
        for (String key : keys) {
            String value = icu.funkye.clever.config.RuntimeSettings.getenv(key);
            if (value != null && !value.isBlank()) return parseBooleanSetting(key, value, fallback);
        }
        return fallback;
    }

    private static Set<String> csvAny(String... keys) {
        for (String key : keys) {
            String value = icu.funkye.clever.config.RuntimeSettings.getenv(key);
            if (value != null && !value.isBlank()) return csvValue(value);
        }
        return Set.of();
    }

    private static Set<String> csv(String key) {
        String value = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return value == null || value.isBlank() ? Set.of() : csvValue(value);
    }

    private static List<String> csvList(String key, List<String> fallback) {
        String value = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        if (value == null || value.isBlank()) return List.copyOf(fallback);
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .distinct()
                .toList();
    }

    private static Set<String> csvValue(String value) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .forEach(result::add);
        return Set.copyOf(result);
    }
}
