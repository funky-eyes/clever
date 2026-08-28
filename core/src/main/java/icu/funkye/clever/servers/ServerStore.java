package icu.funkye.clever.servers;

import java.util.List;
import java.util.Optional;

public interface ServerStore {
    List<ServerRecord> list() throws Exception;
    Optional<ServerRecord> get(String id) throws Exception;
    ServerRecord create(ServerRecord server) throws Exception;
    ServerRecord update(ServerRecord server) throws Exception;
    boolean delete(String id) throws Exception;
}
