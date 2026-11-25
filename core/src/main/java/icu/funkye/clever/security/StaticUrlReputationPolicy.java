package icu.funkye.clever.security;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Pure-static URL reputation core. No DNS, network reputation provider, reflection, or mutable global state. */
public final class StaticUrlReputationPolicy {
    private static final int MAX_PATTERNS = 256;
    private static final int MAX_PATTERN_LENGTH = 512;
    private static final int MAX_URL_CODEPOINTS = 16_384;
    private final Config config;
    private final List<Pattern> allowedPatterns;
    private final List<Pattern> blockedPatterns;

    public StaticUrlReputationPolicy(Config config) {
        this.config = config == null ? Config.defaults() : config;
        this.allowedPatterns = compile(this.config.allowedPatterns());
        this.blockedPatterns = compile(this.config.blockedPatterns());
    }

    public Decision evaluate(String rawUrl) {
        if (rawUrl != null && rawUrl.codePointCount(0, rawUrl.length()) > MAX_URL_CODEPOINTS) {
            return Decision.blocked(Category.MALFORMED_URL);
        }
        final ResourceUriCanonicalizer.ParsedUri parsed;
        try {
            parsed = ResourceUriCanonicalizer.parse(rawUrl);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/StaticUrlReputationPolicy.java:33", invalid);
            return Decision.blocked(Category.MALFORMED_URL);
        }
        if (parsed.host().isEmpty()) return Decision.blocked(Category.MALFORMED_DOMAIN);

        if (matchesDomain(parsed.host(), config.whitelistDomains())) return Decision.allowed(Category.ALLOWLIST_DOMAIN);
        if (matchesPattern(parsed.raw(), allowedPatterns)) return Decision.allowed(Category.ALLOWLIST_PATTERN);
        if (config.blockNonSecureHttp() && !"https".equals(parsed.scheme()))
            return Decision.blocked(Category.INSECURE_SCHEME);
        if (matchesDomain(parsed.host(), config.blockedDomains())) return Decision.blocked(Category.BLOCKED_DOMAIN);
        if (matchesPattern(parsed.raw(), blockedPatterns)) return Decision.blocked(Category.BLOCKED_PATTERN);

        if (config.useHeuristicCheck() && !ResourceUriCanonicalizer.isIpLiteral(parsed.host())) {
            if (shannonEntropy(parsed.host()) > config.entropyThreshold()) {
                return Decision.blocked(Category.HIGH_ENTROPY_DOMAIN);
            }
            if (!IanaTldRegistry.isValidTld(parsed.host())) {
                return Decision.blocked(Category.ILLEGAL_TLD);
            }
            if (!UnicodeDomainSecurity.isSecure(parsed.host())) {
                return Decision.blocked(Category.UNICODE_SPOOFING);
            }
        }
        return Decision.allowed(Category.ALLOWED);
    }

    private static boolean matchesDomain(String host, Set<String> candidates) {
        for (String candidate : candidates) if (ResourceUriCanonicalizer.domainMatches(host, candidate)) return true;
        return false;
    }

    private static boolean matchesPattern(String url, List<Pattern> patterns) {
        if (patterns.isEmpty()) return false;
        for (Pattern pattern : patterns) if (pattern.matcher(url).find()) return true;
        return false;
    }

    static double shannonEntropy(String value) {
        if (value == null || value.isEmpty() || value.length() < 8) return 0.0d;
        int[] frequencies = new int[256];
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte valueByte : bytes) frequencies[valueByte & 255]++;
        double entropy = 0.0d;
        for (int count : frequencies) {
            if (count == 0) continue;
            double p = ((double) count) / bytes.length;
            entropy -= p * (Math.log(p) / Math.log(2.0d));
        }
        return entropy;
    }

    private static List<Pattern> compile(List<String> expressions) {
        if (expressions == null || expressions.isEmpty()) return List.of();
        if (expressions.size() > MAX_PATTERNS) {
            throw new IllegalArgumentException("at most 256 URL reputation patterns may be configured");
        }
        List<Pattern> result = new ArrayList<>(expressions.size());
        for (String expression : expressions) {
            if (expression == null || expression.isBlank() || expression.length() > MAX_PATTERN_LENGTH) {
                throw new IllegalArgumentException("URL reputation patterns must be 1..512 characters");
            }
            if (!SafeRegexPolicy.isSafe(expression)) {
                throw new IllegalArgumentException("URL reputation pattern uses an unsafe regex construct");
            }
            try {
                result.add(Pattern.compile(expression));
            } catch (PatternSyntaxException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/StaticUrlReputationPolicy.java:101", invalid);
                throw new IllegalArgumentException("invalid URL reputation regex");
            }
        }
        return List.copyOf(result);
    }

    public enum Category {
        ALLOWED,
        ALLOWLIST_DOMAIN,
        ALLOWLIST_PATTERN,
        MALFORMED_URL,
        MALFORMED_DOMAIN,
        INSECURE_SCHEME,
        BLOCKED_DOMAIN,
        BLOCKED_PATTERN,
        HIGH_ENTROPY_DOMAIN,
        ILLEGAL_TLD,
        UNICODE_SPOOFING
    }

    public record Decision(boolean allowed, Category category) {
        public static Decision allowed(Category category) {
            return new Decision(true, category);
        }

        public static Decision blocked(Category category) {
            return new Decision(false, category);
        }
    }

    public record Config(
            Set<String> whitelistDomains,
            List<String> allowedPatterns,
            Set<String> blockedDomains,
            List<String> blockedPatterns,
            boolean useHeuristicCheck,
            double entropyThreshold,
            boolean blockNonSecureHttp) {
        public Config {
            whitelistDomains = normalizeDomains(whitelistDomains);
            allowedPatterns = List.copyOf(allowedPatterns == null ? List.of() : allowedPatterns);
            blockedDomains = normalizeDomains(blockedDomains);
            blockedPatterns = List.copyOf(blockedPatterns == null ? List.of() : blockedPatterns);
            if (!Double.isFinite(entropyThreshold) || entropyThreshold < 0.0d || entropyThreshold > 8.0d) {
                throw new IllegalArgumentException("entropy_threshold must be between 0 and 8");
            }
        }

        public static Config defaults() {
            return new Config(Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true);
        }

        private static Set<String> normalizeDomains(Set<String> values) {
            if (values == null || values.isEmpty()) return Set.of();
            LinkedHashSet<String> result = new LinkedHashSet<>();
            for (String value : values) {
                String normalized = ResourceUriCanonicalizer.canonicalDomain(value);
                if (normalized.isEmpty() || normalized.length() > 253) {
                    throw new IllegalArgumentException("invalid URL reputation domain");
                }
                result.add(normalized.toLowerCase(Locale.ROOT));
            }
            if (result.size() > 4096) {
                throw new IllegalArgumentException("at most 4096 URL reputation domains may be configured");
            }
            return Set.copyOf(result);
        }
    }
}
