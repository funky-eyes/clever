package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Only operators can opt a specific pair of registrations into opaque, uninspected messages. */
final class LlmRealtimeBinaryPolicy {
    private static final String SETTING = "CLEVER_LLM_REALTIME_UNINSPECTED_BINARY_TARGETS";
    private static final int MAX_TARGETS = 128;
    private static final int MAX_LENGTH = 32 * 1024;
    private static final String ID = "[A-Za-z0-9_-]{1,64}";
    private static final String VERSION = "(0|[1-9][0-9]{0,18})";
    private static final Pattern TARGET =
            Pattern.compile("(@platform|" + ID + ")/(" + ID + ")@" + VERSION + "/(" + ID + ")@" + VERSION);

    private record Target(String team, String model, long modelVersion, String provider, long providerVersion) {}

    private final Set<Target> targets;

    private LlmRealtimeBinaryPolicy(Set<Target> targets) {
        this.targets = Set.copyOf(targets);
    }

    static LlmRealtimeBinaryPolicy fromSystem() {
        return parse(RuntimeSettings.getenv(SETTING));
    }

    static LlmRealtimeBinaryPolicy parse(String configured) {
        if (configured == null || configured.isBlank()) return new LlmRealtimeBinaryPolicy(Set.of());
        if (configured.length() > MAX_LENGTH) throw invalid();
        Set<Target> targets = new HashSet<>();
        for (String target : configured.split(",", MAX_TARGETS + 1)) {
            var match = TARGET.matcher(target);
            if (targets.size() == MAX_TARGETS || !match.matches()) throw invalid();
            try {
                var entry = new Target(
                        match.group(1),
                        match.group(2),
                        Long.parseLong(match.group(3)),
                        match.group(4),
                        Long.parseLong(match.group(5)));
                if (!targets.add(entry)) throw invalid();
            } catch (NumberFormatException ignored) {
                throw invalid();
            }
        }
        return new LlmRealtimeBinaryPolicy(targets);
    }

    boolean allows(LlmRegistry.Route route) {
        return targets.contains(new Target(
                route.teamId(), route.modelId(), route.modelVersion(), route.providerId(), route.providerVersion()));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid " + SETTING);
    }
}
