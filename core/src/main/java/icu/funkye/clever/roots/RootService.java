package icu.funkye.clever.roots;

import icu.funkye.clever.config.CleverConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runtime-only roots, matching ContextForge v1.0.7: no DB/Redis persistence. */
public final class RootService {
    private final RootPolicy policy;
    private final Map<String, RootRecord> roots = new LinkedHashMap<>();

    public RootService(CleverConfig config) {
        this.policy = new RootPolicy(
                config.rootAllowedSchemes(), config.rootAllowFileScheme(), config.rootAllowedFilePrefixes());
        for (String uri : config.defaultRoots()) add(uri, null); // invalid defaults fail startup intentionally.
    }

    public synchronized List<RootRecord> list() {
        return List.copyOf(new ArrayList<>(roots.values()));
    }

    /** Validate/canonicalize a root without mutating runtime state (used by import dry-runs). */
    public RootRecord validate(String uri, String name) {
        return policy.validate(uri, name);
    }

    public synchronized RootRecord add(String uri, String name) {
        RootRecord root = policy.validate(uri, name);
        if (roots.containsKey(root.uri())) throw new IllegalArgumentException("Root already exists: " + root.uri());
        roots.put(root.uri(), root);
        return root;
    }

    public synchronized RootRecord get(String uri) {
        String canonical = policy.canonicalize(uri);
        RootRecord root = roots.get(canonical);
        if (root == null) throw new RootNotFoundException();
        return root;
    }

    public synchronized RootRecord update(String uri, String name) {
        String canonical = policy.canonicalize(uri);
        RootRecord current = roots.get(canonical);
        if (current == null) throw new RootNotFoundException();
        RootRecord updated = new RootRecord(current.uri(), name == null ? current.name() : policy.validateName(name));
        roots.put(canonical, updated);
        return updated;
    }

    public synchronized void remove(String uri) {
        String canonical = policy.canonicalize(uri);
        if (roots.remove(canonical) == null) throw new RootNotFoundException();
    }

    public static final class RootNotFoundException extends IllegalArgumentException {
        public RootNotFoundException() {
            super("Root not found");
        }
    }
}
