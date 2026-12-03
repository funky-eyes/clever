package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** The caller must match each configured alias, catalog and selected-target source restriction. */
public final class LlmModelNetworks {
    public static final LlmModelNetworks NONE = new LlmModelNetworks(List.of(), List.of(), List.of());
    private static final int MAX_STORAGE = LlmIpRanges.MAX_RANGES * 67 + 2;
    private final List<String> configured;
    private final List<String> inherited;
    private final List<String> target;
    private final LlmIpRanges model;
    private final LlmIpRanges catalog;
    private final LlmIpRanges selectedTarget;

    private LlmModelNetworks(List<String> configured, List<String> inherited, List<String> target) {
        this.configured = List.copyOf(configured);
        this.inherited = List.copyOf(inherited);
        this.target = List.copyOf(target);
        this.model = new LlmIpRanges(this.configured);
        this.catalog = new LlmIpRanges(this.inherited);
        this.selectedTarget = new LlmIpRanges(this.target);
    }

    static LlmModelNetworks read(JsonNode value) {
        var configured = cidrs(value);
        return configured.isEmpty() ? NONE : new LlmModelNetworks(configured, List.of(), List.of());
    }

    public static LlmModelNetworks fromStorage(String configured, String inherited) {
        return fromStorage(configured, inherited, null);
    }

    public static LlmModelNetworks fromStorage(String configured, String inherited, String target) {
        if (configured == null && inherited == null && target == null) return NONE;
        return new LlmModelNetworks(decode(configured), decode(inherited), decode(target));
    }

    public String storageValue() {
        return configured.isEmpty() ? null : OpenAiChatJson.JSON.writeValueAsString(configured);
    }

    /** Return the alias and catalog restrictions without a selected target restriction. */
    public LlmModelNetworks withoutTarget() {
        return target.isEmpty() ? this : new LlmModelNetworks(configured, inherited, List.of());
    }

    public List<String> configured() {
        return configured;
    }

    public List<String> inherited() {
        return inherited;
    }

    boolean allows(InetAddress address) {
        return (model.empty() || model.contains(address))
                && (catalog.empty() || catalog.contains(address))
                && (selectedTarget.empty() || selectedTarget.contains(address));
    }

    private static List<String> decode(String stored) {
        if (stored == null) return List.of();
        if (stored.length() > MAX_STORAGE) throw invalid();
        return cidrs(OpenAiChatJson.JSON.readTree(stored));
    }

    private static List<String> cidrs(JsonNode value) {
        if (value == null || !value.isArray() || value.size() > LlmIpRanges.MAX_RANGES) throw invalid();
        var result = new ArrayList<String>(value.size());
        for (JsonNode entry : value) {
            if (!entry.isTextual() || entry.textValue().length() > 64) throw invalid();
            result.add(entry.textValue());
        }
        return result;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected a bounded list of IPv4 or IPv6 addresses or CIDR ranges.");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof LlmModelNetworks networks
                && configured.equals(networks.configured)
                && inherited.equals(networks.inherited)
                && target.equals(networks.target);
    }

    @Override
    public int hashCode() {
        return Objects.hash(configured, inherited, target);
    }
}
