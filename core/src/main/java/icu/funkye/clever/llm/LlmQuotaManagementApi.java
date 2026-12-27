package icu.funkye.clever.llm;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.DateTimeException;
import java.util.List;

final class LlmQuotaManagementApi {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String RESOURCE = "llm_quota_policy";
    private static final String[] FIELDS = LlmQuotaPolicy.DEFINITION_FIELDS.toArray(String[]::new);
    private static final String[] UPDATE_FIELDS = java.util.stream.Stream.concat(
                    java.util.stream.Stream.of("version"), LlmQuotaPolicy.DEFINITION_FIELDS.stream())
            .toArray(String[]::new);
    private final LlmQuotaStore quotas;

    LlmQuotaManagementApi(LlmQuotaStore quotas) {
        this.quotas = quotas;
    }

    @FunctionalInterface
    interface Guard {
        GatewayHandler protect(String resource, AuditAction action, GatewayHandler handler);
    }

    @FunctionalInterface
    interface Body {
        ObjectNode read(GatewayRequest request, String... fields);
    }

    void register(Router router, Guard guard, Body body) {
        for (String path : List.of("/teams/{team}/llm/quota-policies", "/llm/quota-policies")) {
            String item = path + "/{id}";
            router.get(path, guard.protect(RESOURCE, AuditAction.READ, request -> {
                var result = JSON.createObjectNode();
                var items = result.putArray("items");
                quotas.policies(team(request)).forEach(policy -> items.add(policy.toJson()));
                return GatewayResponse.json(200, result.toString());
            }));
            router.get(
                    item,
                    guard.protect(
                            RESOURCE,
                            AuditAction.READ,
                            request -> GatewayResponse.json(
                                    200,
                                    quotas.policy(team(request), request.pathParam("id"))
                                            .toJson()
                                            .toString())));
            router.post(
                    path,
                    guard.protect(
                            RESOURCE,
                            AuditAction.CREATE,
                            request -> validate(() -> {
                                var definition = LlmQuotaPolicy.parse(body.read(request, FIELDS));
                                var policy = quotas.createPolicy(team(request), definition);
                                return GatewayResponse.json(201, policy.toJson().toString());
                            })));
            router.put(
                    item,
                    guard.protect(
                            RESOURCE,
                            AuditAction.UPDATE,
                            request -> validate(() -> {
                                var input = body.read(request, UPDATE_FIELDS);
                                var expected = input.path("version");
                                if (!expected.isIntegralNumber()
                                        || !expected.canConvertToLong()
                                        || expected.longValue() < 0) {
                                    throw new IllegalArgumentException("Expected a nonnegative integer version");
                                }
                                var policy = quotas.replacePolicy(
                                        team(request),
                                        request.pathParam("id"),
                                        expected.longValue(),
                                        LlmQuotaPolicy.parse(input));
                                return GatewayResponse.json(200, policy.toJson().toString());
                            })));
            router.delete(
                    item,
                    guard.protect(
                            RESOURCE,
                            AuditAction.DELETE,
                            request -> validate(() -> {
                                var version = request.queryParams().get("version");
                                if (request.queryParams().size() != 1
                                        || version == null
                                        || version.size() != 1
                                        || !version.getFirst().matches("[0-9]{1,19}")) {
                                    throw new IllegalArgumentException(
                                            "Expected exactly one nonnegative integer version");
                                }
                                quotas.deletePolicy(
                                        team(request), request.pathParam("id"), Long.parseLong(version.getFirst()));
                                return GatewayResponse.empty(204);
                            })));
        }
    }

    private static String team(GatewayRequest request) {
        String team = request.pathParam("team");
        return team == null ? LlmRegistry.PLATFORM : team;
    }

    @FunctionalInterface
    private interface Operation {
        GatewayResponse run() throws Exception;
    }

    private static GatewayResponse validate(Operation operation) throws Exception {
        try {
            return operation.run();
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return GatewayResponse.json(
                    400,
                    JSON.createObjectNode()
                            .put("detail", "Invalid LLM quota policy")
                            .toString());
        }
    }
}
