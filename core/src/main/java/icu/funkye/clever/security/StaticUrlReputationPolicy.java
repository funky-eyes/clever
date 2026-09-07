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
            return Decision.blocked(Category.MALFORMED_URL);
        }
        if (parsed.host().isEmpty()) return Decision.blocked(Category.MALFORMED_DOMAIN);

        if (matchesDomain(parsed.host(), config.whitelistDomains())) return Decision.allowed(Category.ALLOWLIST_DOMAIN);
        if (matchesPattern(parsed.raw(), allowedPatterns)) return Decision.allowed(Category.ALLOWLIST_PATTERN);
        if (config.blockNonSecureHttp() && !"https".equals(parsed.scheme())) return Decision.blocked(Category.INSECURE_SCHEME);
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
            if (!safeRegexSubset(expression)) {
                throw new IllegalArgumentException("URL reputation pattern uses an unsafe regex construct");
            }
            try {
                result.add(Pattern.compile(expression));
            } catch (PatternSyntaxException invalid) {
                throw new IllegalArgumentException("invalid URL reputation regex");
            }
        }
        return List.copyOf(result);
    }

    private static boolean safeRegexSubset(String expression) {
        record Group(boolean hasAlternation, boolean hasQuantifier) {
            Group withAlternation() { return new Group(true, hasQuantifier); }
            Group withQuantifier() { return new Group(hasAlternation, true); }
        }
        List<Group> groups = new ArrayList<>();
        boolean escaped = false;
        boolean characterClass = false;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (escaped) {
                if ((ch >= '1' && ch <= '9') || ch == 'k') return false;
                escaped = false;
                continue;
            }
            if (ch == '\\') { escaped = true; continue; }
            if (characterClass) { if (ch == ']') characterClass = false; continue; }
            if (ch == '[') { characterClass = true; continue; }
            if (ch == '(') {
                if (i + 1 < expression.length() && expression.charAt(i + 1) == '?') {
                    if (i + 2 >= expression.length() || expression.charAt(i + 2) != ':') return false;
                    i += 2;
                }
                groups.add(new Group(false, false));
                continue;
            }
            if (ch == '|') {
                if (!groups.isEmpty()) groups.set(groups.size() - 1, groups.get(groups.size() - 1).withAlternation());
                continue;
            }
            if (isRegexQuantifierStart(ch)) {
                if (!groups.isEmpty()) groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                continue;
            }
            if (ch == ')' && !groups.isEmpty()) {
                Group closed = groups.remove(groups.size() - 1);
                int next = i + 1;
                boolean quantified = next < expression.length() && isRegexQuantifierStart(expression.charAt(next));
                if (quantified && (closed.hasAlternation() || closed.hasQuantifier())) return false;
                if (!groups.isEmpty() && closed.hasQuantifier()) {
                    groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                }
            }
        }
        return !escaped && !characterClass;
    }

    private static boolean isRegexQuantifierStart(char ch) {
        return ch == '*' || ch == '+' || ch == '?' || ch == '{';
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
        public static Decision allowed(Category category) { return new Decision(true, category); }
        public static Decision blocked(Category category) { return new Decision(false, category); }
    }

    public record Config(Set<String> whitelistDomains, List<String> allowedPatterns,
                         Set<String> blockedDomains, List<String> blockedPatterns,
                         boolean useHeuristicCheck, double entropyThreshold, boolean blockNonSecureHttp) {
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
