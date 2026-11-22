package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;

import java.util.Objects;

/** Explicit fields prevent record equality from recursively traversing unbounded JSON. */
final class ExactSnapshotRecords {
    private ExactSnapshotRecords() {}

    private static boolean eq(Object a, Object b) {
        return Objects.equals(a, b);
    }

    static boolean gateway(GatewayRecord a, GatewayRecord b) {
        return b != null
                && uniqueHeaderNames(a)
                && uniqueHeaderNames(b)
                && eq(a.id(), b.id())
                && eq(a.name(), b.name())
                && eq(a.url(), b.url())
                && eq(a.transport(), b.transport())
                && eq(a.authType(), b.authType())
                && ExactSnapshotJson.same(a.oauthConfig(), b.oauthConfig())
                && a.enabled() == b.enabled()
                && a.visibility() == b.visibility()
                && eq(a.teamId(), b.teamId())
                && eq(a.ownerId(), b.ownerId())
                && eq(a.addHeaders(), b.addHeaders())
                && eq(a.removeHeaders(), b.removeHeaders())
                && a.createdAt() == b.createdAt()
                && a.updatedAt() == b.updatedAt()
                && a.version() == b.version()
                && a.toolCount() == b.toolCount()
                && a.promptCount() == b.promptCount()
                && a.resourceCount() == b.resourceCount()
                && a.mode() == b.mode();
    }

    private static boolean uniqueHeaderNames(GatewayRecord record) {
        var names = new java.util.HashSet<String>();
        for (String name : record.addHeaders().keySet()) {
            if (!names.add(name.toLowerCase(java.util.Locale.ROOT))) return false;
        }
        return true;
    }

    static boolean tool(ToolRecord a, ToolRecord b) {
        return b != null
                && eq(a.id(), b.id())
                && eq(a.gatewayId(), b.gatewayId())
                && eq(a.name(), b.name())
                && eq(a.description(), b.description())
                && ExactSnapshotJson.same(a.inputSchema(), b.inputSchema())
                && ExactSnapshotJson.same(a.outputSchema(), b.outputSchema())
                && ExactSnapshotJson.same(a.annotations(), b.annotations())
                && ExactSnapshotJson.same(a.meta(), b.meta())
                && ExactSnapshotJson.same(a.descriptor(), b.descriptor())
                && a.enabled() == b.enabled()
                && a.visibility() == b.visibility()
                && eq(a.teamId(), b.teamId())
                && eq(a.ownerId(), b.ownerId())
                && a.createdAt() == b.createdAt()
                && a.updatedAt() == b.updatedAt()
                && a.version() == b.version();
    }

    static boolean local(LocalToolRecord a, LocalToolRecord b) {
        return b != null
                && eq(a.id(), b.id())
                && eq(a.name(), b.name())
                && eq(a.displayName(), b.displayName())
                && eq(a.url(), b.url())
                && eq(a.requestType(), b.requestType())
                && eq(a.description(), b.description())
                && ExactSnapshotJson.same(a.headers(), b.headers())
                && ExactSnapshotJson.same(a.inputSchema(), b.inputSchema())
                && ExactSnapshotJson.same(a.outputSchema(), b.outputSchema())
                && ExactSnapshotJson.same(a.annotations(), b.annotations())
                && ExactSnapshotJson.same(a.extensionMetadata(), b.extensionMetadata())
                && eq(a.jsonPathFilter(), b.jsonPathFilter())
                && ExactSnapshotJson.same(a.tags(), b.tags())
                && eq(a.authType(), b.authType())
                && ExactSnapshotJson.same(a.authConfig(), b.authConfig())
                && eq(a.rateLimit(), b.rateLimit())
                && eq(a.timeoutMs(), b.timeoutMs())
                && eq(a.baseUrl(), b.baseUrl())
                && eq(a.pathTemplate(), b.pathTemplate())
                && ExactSnapshotJson.same(a.queryMapping(), b.queryMapping())
                && ExactSnapshotJson.same(a.headerMapping(), b.headerMapping())
                && ExactSnapshotJson.same(a.cookieMapping(), b.cookieMapping())
                && eq(a.bodyMode(), b.bodyMode())
                && eq(a.bodyArgument(), b.bodyArgument())
                && eq(a.bodyContentType(), b.bodyContentType())
                && a.exposePassthrough() == b.exposePassthrough()
                && ExactSnapshotJson.same(a.allowlist(), b.allowlist())
                && ExactSnapshotJson.same(a.pluginChainPre(), b.pluginChainPre())
                && ExactSnapshotJson.same(a.pluginChainPost(), b.pluginChainPost())
                && a.enabled() == b.enabled()
                && a.visibility() == b.visibility()
                && eq(a.teamId(), b.teamId())
                && eq(a.ownerId(), b.ownerId())
                && a.createdAt() == b.createdAt()
                && a.updatedAt() == b.updatedAt()
                && a.version() == b.version();
    }

    static boolean agent(A2AAgentRecord a, A2AAgentRecord b) {
        return b != null
                && eq(a.id(), b.id())
                && eq(a.name(), b.name())
                && eq(a.endpointUrl(), b.endpointUrl())
                && eq(a.agentType(), b.agentType())
                && eq(a.protocolVersion(), b.protocolVersion())
                && eq(a.description(), b.description())
                && eq(a.passthroughHeaders(), b.passthroughHeaders())
                && eq(a.authType(), b.authType())
                && ExactSnapshotJson.same(a.authConfig(), b.authConfig())
                && eq(a.tags(), b.tags())
                && eq(a.timeoutMs(), b.timeoutMs())
                && a.enabled() == b.enabled()
                && a.visibility() == b.visibility()
                && eq(a.teamId(), b.teamId())
                && eq(a.ownerId(), b.ownerId())
                && a.createdAt() == b.createdAt()
                && a.updatedAt() == b.updatedAt()
                && a.version() == b.version();
    }

    static boolean service(GrpcServiceRecord a, GrpcServiceRecord b) {
        return b != null
                && eq(a.id(), b.id())
                && eq(a.name(), b.name())
                && eq(a.target(), b.target())
                && eq(a.description(), b.description())
                && a.reflectionEnabled() == b.reflectionEnabled()
                && a.tlsEnabled() == b.tlsEnabled()
                && eq(a.tlsCertPath(), b.tlsCertPath())
                && eq(a.tlsKeyPath(), b.tlsKeyPath())
                && ExactSnapshotJson.same(a.grpcMetadata(), b.grpcMetadata())
                && eq(a.tags(), b.tags())
                && eq(a.timeoutMs(), b.timeoutMs())
                && eq(a.maxMessageBytes(), b.maxMessageBytes())
                && a.enabled() == b.enabled()
                && a.visibility() == b.visibility()
                && eq(a.teamId(), b.teamId())
                && eq(a.ownerId(), b.ownerId())
                && a.createdAt() == b.createdAt()
                && a.updatedAt() == b.updatedAt()
                && a.version() == b.version();
    }

    static boolean method(GrpcMethodDefinition a, GrpcMethodDefinition b) {
        return b != null
                && eq(a.serviceName(), b.serviceName())
                && eq(a.methodName(), b.methodName())
                && eq(a.fullName(), b.fullName())
                && eq(a.inputType(), b.inputType())
                && eq(a.outputType(), b.outputType())
                && a.clientStreaming() == b.clientStreaming()
                && a.serverStreaming() == b.serverStreaming()
                && ExactSnapshotJson.same(a.inputSchema(), b.inputSchema())
                && ExactSnapshotJson.same(a.outputSchema(), b.outputSchema());
    }

    static boolean discovery(GrpcDiscoverySnapshot a, GrpcDiscoverySnapshot b) {
        if (b == null
                || !eq(a.serviceId(), b.serviceId())
                || a.configVersion() != b.configVersion()
                || a.reachable() != b.reachable()
                || a.serviceCount() != b.serviceCount()
                || !eq(a.descriptorSetBase64(), b.descriptorSetBase64())
                || a.lastReflection() != b.lastReflection()
                || a.methods().size() != b.methods().size()) return false;
        for (int i = 0; i < a.methods().size(); i++)
            if (!method(a.methods().get(i), b.methods().get(i))) return false;
        return true;
    }
}
