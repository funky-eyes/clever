package icu.funkye.clever.llm;

import java.util.HashMap;
import java.util.Map;

/** Only the effective values used by this attempt travel to asynchronous settlement. */
public record LlmBudgetTags(Map<String, String> caller, Map<String, String> model, Map<String, String> target) {
    public static final LlmBudgetTags EMPTY = new LlmBudgetTags(Map.of(), Map.of(), Map.of());
    static final int MAX_EFFECTIVE = 3 * 32;

    public LlmBudgetTags {
        caller = LlmResourceTags.immutable(caller, MAX_EFFECTIVE);
        model = LlmResourceTags.immutable(model);
        target = LlmResourceTags.immutable(target);
    }

    public record Key(String team, String subject) {}

    public record Assignment(long version, Map<String, String> tags) {
        public Assignment {
            tags = LlmResourceTags.immutable(tags);
        }
    }

    public static LlmRegistry.Model resolve(Map<Key, Assignment> bindings, String credential, LlmRegistry.Model route) {
        if (bindings.isEmpty()) return route;
        String team = route.teamId();
        var effective = new HashMap<String, String>();
        if (route.selectedMemberId() != null)
            effective.putAll(tags(bindings, team, "member/" + route.selectedMemberId()));
        effective.putAll(tags(bindings, team, "team/" + team));
        effective.putAll(tags(bindings, team, "caller/" + credential));
        var model = tags(bindings, team, "model/" + route.id());
        var target = tags(bindings, team, "target/" + route.id() + ":" + route.providerId());
        return route.withBudgetTags(new LlmBudgetTags(effective, model, target));
    }

    private static Map<String, String> tags(Map<Key, Assignment> bindings, String team, String subject) {
        var row = bindings.get(new Key(team, subject));
        return row == null ? Map.of() : row.tags();
    }

    boolean matches(Map<String, String> callerTags, Map<String, String> modelTags) {
        if (!caller.entrySet().containsAll(callerTags.entrySet())) return false;
        for (var tag : modelTags.entrySet()) {
            if (!tag.getValue().equals(model.get(tag.getKey()))
                    && !tag.getValue().equals(target.get(tag.getKey()))) return false;
        }
        return true;
    }
}
