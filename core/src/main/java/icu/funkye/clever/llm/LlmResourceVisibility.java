package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;

/** Applies current caller and model grants to immutable resource bindings. */
final class LlmResourceVisibility {
    private LlmResourceVisibility() {}

    static boolean file(
            JdbcLlmResourceSnapshotLoader.Snapshot resources,
            JdbcLlmCompositeSnapshotLoader.Snapshot auth,
            String team,
            String caller,
            String id,
            long now) {
        var binding = resources.files().get(id);
        if (binding == null
                || binding.deleted()
                || !binding.entry().teamId().equals(team)
                || binding.entry().expiresAt() != null && binding.entry().expiresAt() <= now
                || !active(auth, team, caller, now)) return false;
        var file = binding.entry();
        boolean granted = auth.routes().resolve(caller, team, file.alias()).stream()
                .anyMatch(route -> route.priority() == 0
                        && file.alias().equals(route.registrationAlias())
                        && file.modelId().equals(route.modelId())
                        && file.providerId().equals(route.providerId())
                        && file.providerVersion() == route.providerVersion()
                        && route.capability() == LlmRegistry.Capability.FILES
                        && OpenAiResourceTransport.supports(route.adapter()));
        if (!granted) return false;
        return binding.sourceJobId() == null || job(resources, auth, team, caller, binding.sourceJobId(), now);
    }

    static boolean job(
            JdbcLlmResourceSnapshotLoader.Snapshot resources,
            JdbcLlmCompositeSnapshotLoader.Snapshot auth,
            String team,
            String caller,
            String id,
            long now) {
        var job = resources.jobs().get(id);
        if (job == null || !job.teamId().equals(team) || !active(auth, team, caller, now)) return false;
        boolean granted = auth.routes().resolve(caller, team, job.alias()).stream()
                .anyMatch(route -> route.priority() == 0
                        && job.alias().equals(route.registrationAlias())
                        && job.modelId().equals(route.modelId())
                        && job.providerId().equals(route.providerId())
                        && job.providerVersion() == route.providerVersion()
                        && job.providerModel().equals(route.providerModel())
                        && job.kind().equals(route.capability().wireName())
                        && ("video".equals(job.kind())
                                ? LlmRegistry.supportsModel(route.adapter(), route.capability(), route.providerModel())
                                : OpenAiResourceTransport.supports(route.adapter())));
        if (!granted) return false;
        for (var input : job.inputs().values()) {
            boolean inputGranted = auth.routes().resolve(caller, team, input.alias()).stream()
                    .anyMatch(route -> route.priority() == 0
                            && input.alias().equals(route.registrationAlias())
                            && input.modelId().equals(route.modelId())
                            && job.providerId().equals(route.providerId())
                            && route.capability() == LlmRegistry.Capability.FILES);
            if (!inputGranted) return false;
        }
        return true;
    }

    private static boolean active(JdbcLlmCompositeSnapshotLoader.Snapshot auth, String team, String caller, long now) {
        try {
            // The request boundary separately verifies the signed bearer and bootstrap anchor.
            auth.authentication().resourceCaller(caller, team, now, true);
            return true;
        } catch (AuthenticationException denied) {
            return false;
        }
    }
}
