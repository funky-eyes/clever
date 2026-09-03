from pathlib import Path

path = Path("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java")
text = path.read_text()
old = '''        JsonNode result = ToolRetryExecutor.execute(
                () -> invokeToolAttempt(name, params, arguments, request, audienceName, grpc, a2a, local, federated),
                (attemptResult, retriesPerformed) -> {
                    try {
                        return plugins.retryAfterTool(name, arguments, attemptResult, request.principal(),
                                serverScopeId(), audienceName, activeTeamId, retriesPerformed);
'''
new = '''        final JsonNode effectiveArguments = arguments;
        final Optional<A2AAgentRecord> resolvedA2a = a2a;
        JsonNode result = ToolRetryExecutor.execute(
                () -> invokeToolAttempt(name, params, effectiveArguments, request, audienceName, grpc, resolvedA2a, local, federated),
                (attemptResult, retriesPerformed) -> {
                    try {
                        return plugins.retryAfterTool(name, effectiveArguments, attemptResult, request.principal(),
                                serverScopeId(), audienceName, activeTeamId, retriesPerformed);
'''
if text.count(old) != 1:
    raise SystemExit("retry lambda anchor changed")
path.write_text(text.replace(old, new, 1))
