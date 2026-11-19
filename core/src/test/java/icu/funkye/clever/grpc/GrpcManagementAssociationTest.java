package icu.funkye.clever.grpc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcManagementAssociationTest {
    @Test
    void findsVirtualServerAssociationsBeforeGrpcDeletion() throws Exception {
        ServerStore associated = serverStore(List.of(server("server-1", Set.of("grpc-1"))));
        ServerStore unrelated = serverStore(List.of(server("server-2", Set.of("grpc-2"))));

        assertThat(GrpcManagementApi.associatedServerId(associated, "grpc-1")).isEqualTo("server-1");
        assertThat(GrpcManagementApi.associatedServerId(unrelated, "grpc-1")).isNull();
        assertThat(GrpcManagementApi.associatedServerId(null, "grpc-1")).isNull();
    }

    private static ServerStore serverStore(List<ServerRecord> values) {
        return (ServerStore) Proxy.newProxyInstance(
                ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                    if ("list".equals(method.getName())) return values;
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ServerRecord server(String id, Set<String> grpcIds) {
        return new ServerRecord(
                id,
                id,
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                grpcIds,
                1L,
                1L,
                0L);
    }
}
