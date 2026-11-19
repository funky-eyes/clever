package icu.funkye.clever.testsupport;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Deterministic in-memory A2A store for configuration/server unit tests. */
public final class InMemoryA2AAgentStore implements A2AAgentStore {
    private final Map<String, A2AAgentRecord> agents = new LinkedHashMap<>();

    @Override
    public List<A2AAgentRecord> list(boolean includeInactive) {
        return agents.values().stream()
                .filter(v -> includeInactive || v.enabled())
                .toList();
    }

    @Override
    public Optional<A2AAgentRecord> get(String id) {
        return Optional.ofNullable(agents.get(id));
    }

    @Override
    public Optional<A2AAgentRecord> findByName(String name) {
        return agents.values().stream().filter(v -> v.name().equals(name)).findFirst();
    }

    @Override
    public A2AAgentRecord create(A2AAgentRecord agent) {
        if (agents.containsKey(agent.id()) || findByName(agent.name()).isPresent()) {
            throw new IllegalArgumentException("A2A agent conflict: " + agent.name());
        }
        agents.put(agent.id(), agent);
        return agent;
    }

    @Override
    public A2AAgentRecord update(A2AAgentRecord agent, long expectedVersion) {
        A2AAgentRecord current = agents.get(agent.id());
        if (current == null || current.version() != expectedVersion) {
            throw new IllegalStateException("A2A agent version conflict");
        }
        Optional<A2AAgentRecord> nameConflict = findByName(agent.name()).filter(v -> !v.id().equals(agent.id()));
        if (nameConflict.isPresent()) throw new IllegalArgumentException("A2A agent conflict: " + agent.name());
        A2AAgentRecord written = new A2AAgentRecord(
                agent.id(),
                agent.name(),
                agent.endpointUrl(),
                agent.agentType(),
                agent.protocolVersion(),
                agent.description(),
                agent.passthroughHeaders(),
                agent.authType(),
                agent.authConfig(),
                agent.tags(),
                agent.timeoutMs(),
                agent.enabled(),
                agent.visibility(),
                agent.teamId(),
                agent.ownerId(),
                agent.createdAt(),
                agent.updatedAt(),
                expectedVersion + 1);
        agents.put(written.id(), written);
        return written;
    }

    @Override
    public boolean delete(String id) {
        return agents.remove(id) != null;
    }
}
