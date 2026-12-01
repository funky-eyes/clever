package icu.funkye.clever.grpc;

import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Projects fresh durable gRPC reflection snapshots into the unified MCP Tool catalog. */
public final class GrpcMcpToolProvider {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_EXPOSED_METHODS = 4096;
    private static final int MAX_SLUG_CHARS = 28;
    private final GrpcServiceStore store;
    private final GrpcUnaryInvoker invoker;

    public GrpcMcpToolProvider(GrpcServiceStore store, GrpcUnaryInvoker invoker) {
        this.store = Objects.requireNonNull(store, "store");
        this.invoker = Objects.requireNonNull(invoker, "invoker");
    }

    public List<Binding> list(Principal principal) throws Exception {
        if (principal == null || !principal.hasPermission("grpc.read")) return List.of();
        ArrayList<Binding> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (GrpcServiceRecord service : store.list(false)) {
            if (!eligible(service, principal, "grpc.read")) continue;
            Optional<GrpcDiscoverySnapshot> snapshot = freshSnapshot(service);
            if (snapshot.isEmpty()) continue;
            for (GrpcMethodDefinition method : snapshot.get().methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                if (result.size() >= MAX_EXPOSED_METHODS) {
                    throw new IllegalStateException("gRPC MCP tool catalog exceeds the bounded method limit");
                }
                Binding binding = new Binding(service, snapshot.get(), method, toolName(service, method));
                if (!names.add(binding.toolName())) {
                    throw new IllegalStateException("gRPC MCP tool name collision");
                }
                result.add(binding);
            }
        }
        return List.copyOf(result);
    }

    /**
     * Resolves registered unary methods for Tool Preview without executing a
     * unary RPC or re-running Reflection. The name prefix eliminates unrelated
     * discovery reads. A Virtual Server supplies its exact associated service
     * IDs so it never scans the global gRPC service catalog.
     *
     * <p>Returns all exact matches rather than the first one: provider/name
     * collisions must remain visible to the caller's ambiguity guard.</p>
     *
     * @param allowedServiceIds null for unscoped lookup; otherwise only the
     *                          explicitly associated service IDs are eligible
     */
    public List<Binding> findForPreview(String toolName, Principal principal, Set<String> allowedServiceIds)
            throws Exception {
        if (toolName == null
                || !toolName.startsWith("grpc_")
                || principal == null
                || !principal.hasPermission("grpc.read")
                || (allowedServiceIds != null && allowedServiceIds.isEmpty())) {
            return List.of();
        }

        List<GrpcServiceRecord> candidates;
        if (allowedServiceIds == null) {
            candidates = store.list(false);
        } else {
            ArrayList<GrpcServiceRecord> associated = new ArrayList<>();
            for (String id : allowedServiceIds) {
                if (id != null && !id.isBlank()) store.get(id).ifPresent(associated::add);
            }
            candidates = associated;
        }

        ArrayList<Binding> matches = new ArrayList<>();
        for (GrpcServiceRecord service : candidates) {
            if (!eligible(service, principal, "grpc.read")) continue;
            // The exported Tool name starts with this stable service slug.
            // Do not read the Reflection Snapshot for nonmatching services.
            String prefix = "grpc_" + slug(service.name(), "service") + "_";
            if (!toolName.startsWith(prefix)) continue;

            Optional<GrpcDiscoverySnapshot> snapshot = freshSnapshot(service);
            if (snapshot.isEmpty()) continue;
            for (GrpcMethodDefinition method : snapshot.get().methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                String candidate = toolName(service, method);
                if (candidate.equals(toolName)) {
                    matches.add(new Binding(service, snapshot.get(), method, candidate));
                }
            }
        }
        return List.copyOf(matches);
    }

    public Optional<Binding> findForInvoke(String toolName, Principal principal) throws Exception {
        if (toolName == null || toolName.isBlank() || principal == null || !principal.hasPermission("grpc.invoke")) {
            return Optional.empty();
        }
        for (GrpcServiceRecord service : store.list(false)) {
            if (!eligible(service, principal, "grpc.invoke")) continue;
            Optional<GrpcDiscoverySnapshot> snapshot = freshSnapshot(service);
            if (snapshot.isEmpty()) continue;
            for (GrpcMethodDefinition method : snapshot.get().methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                String candidate = toolName(service, method);
                if (candidate.equals(toolName)) {
                    return Optional.of(new Binding(service, snapshot.get(), method, candidate));
                }
            }
        }
        return Optional.empty();
    }

    public ObjectNode toolJson(Binding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", binding.toolName());
        String description = "Invoke gRPC " + binding.method().fullName() + " via "
                + binding.service().name();
        if (binding.service().description() != null
                && !binding.service().description().isBlank()) {
            description += ": " + binding.service().description();
        }
        node.put("description", description);
        node.set(
                "inputSchema",
                binding.method().inputSchema() == null
                        ? JSON.createObjectNode().put("type", "object")
                        : binding.method().inputSchema().deepCopy());
        if (binding.method().outputSchema() != null)
            node.set("outputSchema", binding.method().outputSchema().deepCopy());
        ObjectNode meta = node.putObject("_meta");
        meta.put("clever/provider", "grpc");
        meta.put("clever/grpcServiceId", binding.service().id());
        meta.put("clever/grpcServiceName", binding.service().name());
        meta.put("clever/grpcMethod", binding.method().fullName());
        meta.put("clever/grpcInputType", binding.method().inputType());
        meta.put("clever/grpcOutputType", binding.method().outputType());
        return node;
    }

    public JsonNode invoke(Binding binding, JsonNode arguments) throws Exception {
        return invoker.invokeUnary(binding.service(), binding.snapshot(), binding.method(), arguments);
    }

    public JsonNode invoke(
            Binding binding,
            JsonNode arguments,
            icu.funkye.clever.upstream.McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        return invoker.invokeUnary(binding.service(), binding.snapshot(), binding.method(), arguments, beforeDispatch);
    }

    // Legacy MCP and Tool Preview read the persisted reflection result here. The production
    // MCP snapshot loads registrations and discovery results together in one background transaction.
    // A matching version is necessary, but reflection can publish a new result for the same version.
    private Optional<GrpcDiscoverySnapshot> freshSnapshot(GrpcServiceRecord service) throws Exception {
        Optional<GrpcDiscoverySnapshot> snapshot = store.discovery(service.id());
        if (snapshot.isEmpty()) return Optional.empty();
        GrpcDiscoverySnapshot value = snapshot.get();
        if (!value.reachable() || value.configVersion() != service.version()) return Optional.empty();
        return snapshot;
    }

    private static boolean eligible(GrpcServiceRecord service, Principal principal, String permission) {
        return service.enabled()
                && PermissionPolicy.can(
                        principal, permission, service.visibility(), service.teamId(), service.ownerId());
    }

    public static String toolName(GrpcServiceRecord service, GrpcMethodDefinition method) {
        String serviceSlug = slug(service.name(), "service");
        String methodSlug = slug(method.methodName(), "method");
        String digest = digest(service.id() + "\n" + method.fullName());
        return "grpc_" + serviceSlug + "_" + methodSlug + "_" + digest;
    }

    private static String slug(String value, String fallback) {
        StringBuilder result = new StringBuilder();
        boolean underscore = false;
        if (value != null) {
            for (int i = 0; i < value.length() && result.length() < MAX_SLUG_CHARS; i++) {
                char c = value.charAt(i);
                boolean asciiAlphaNumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
                if (asciiAlphaNumeric) {
                    result.append(c);
                    underscore = false;
                } else if (!underscore && result.length() > 0) {
                    result.append('_');
                    underscore = true;
                }
            }
        }
        while (!result.isEmpty() && result.charAt(result.length() - 1) == '_') result.setLength(result.length() - 1);
        return result.isEmpty() ? fallback : result.toString();
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes, 0, 6);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcMcpToolProvider.java:214", e);
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record Binding(
            GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot, GrpcMethodDefinition method, String toolName) {
        public Binding {
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(toolName, "toolName");
        }
    }
}
