package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** MySQL/PostgreSQL/H2-portable gRPC registry; authentication metadata is encrypted at rest. */
public final class JdbcGrpcServiceStore implements GrpcServiceStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private final DataSource dataSource;
    private final SecretCipher cipher;

    public JdbcGrpcServiceStore(DataSource dataSource, SecretCipher cipher) {
        this.dataSource = dataSource;
        this.cipher = cipher;
    }

    @Override
    public List<GrpcServiceRecord> list(boolean includeInactive) throws Exception {
        String sql = "SELECT * FROM clever_grpc_service" + (includeInactive ? "" : " WHERE enabled=TRUE") + " ORDER BY name,id";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            ArrayList<GrpcServiceRecord> out = new ArrayList<>();
            while (rs.next()) out.add(read(rs));
            return List.copyOf(out);
        }
    }

    @Override public Optional<GrpcServiceRecord> get(String id) throws Exception {
        return one("SELECT * FROM clever_grpc_service WHERE id=?", id, null);
    }

    @Override public Optional<GrpcServiceRecord> findByName(String name) throws Exception {
        return one("SELECT * FROM clever_grpc_service WHERE name_hash=?", StableKeyHash.sha256(name), name);
    }

    @Override
    public GrpcServiceRecord create(GrpcServiceRecord service) throws Exception {
        String sql = """
                INSERT INTO clever_grpc_service
                (id,name,name_hash,target,description,reflection_enabled,tls_enabled,tls_cert_path,tls_key_path,
                 grpc_metadata_enc,tags_json,timeout_ms,max_message_bytes,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, service.id());
            int i = bindMutable(ps, service, 2);
            ps.setLong(i++, service.createdAt());
            ps.setLong(i++, service.updatedAt());
            ps.setLong(i, service.version());
            ps.executeUpdate();
        }
        return get(service.id()).orElseThrow();
    }

    @Override
    public GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) throws Exception {
        String sql = """
                UPDATE clever_grpc_service SET name=?,name_hash=?,target=?,description=?,reflection_enabled=?,tls_enabled=?,
                tls_cert_path=?,tls_key_path=?,grpc_metadata_enc=?,tags_json=?,timeout_ms=?,max_message_bytes=?,enabled=?,
                visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = bindMutable(ps, service, 1);
            ps.setLong(i++, service.updatedAt());
            ps.setString(i++, service.id());
            ps.setLong(i, expectedVersion);
            if (ps.executeUpdate() != 1) throw new IllegalStateException(
                    "gRPC service version conflict or missing entity: id=" + service.id() + ", expectedVersion=" + expectedVersion);
        }
        return get(service.id()).orElseThrow();
    }

    @Override public boolean delete(String id) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("DELETE FROM clever_grpc_service WHERE id=?")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        }
    }

    private Optional<GrpcServiceRecord> one(String sql, String value, String exactName) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                GrpcServiceRecord record = read(rs);
                return exactName == null || exactName.equals(record.name()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private int bindMutable(PreparedStatement ps, GrpcServiceRecord service, int i) throws Exception {
        ps.setString(i++, service.name());
        ps.setString(i++, StableKeyHash.sha256(service.name()));
        ps.setString(i++, service.target());
        ps.setString(i++, service.description());
        ps.setBoolean(i++, service.reflectionEnabled());
        ps.setBoolean(i++, service.tlsEnabled());
        ps.setString(i++, service.tlsCertPath());
        ps.setString(i++, service.tlsKeyPath());
        ps.setString(i++, encryptJson(service.grpcMetadata()));
        ps.setString(i++, JSON.writeValueAsString(service.tags()));
        ps.setLong(i++, service.timeoutMs());
        ps.setLong(i++, service.maxMessageBytes());
        ps.setBoolean(i++, service.enabled());
        ps.setString(i++, service.visibility().wireValue());
        ps.setString(i++, service.teamId());
        ps.setString(i++, service.ownerId());
        return i;
    }

    private GrpcServiceRecord read(ResultSet rs) throws Exception {
        return new GrpcServiceRecord(
                rs.getString("id"), rs.getString("name"), rs.getString("target"), rs.getString("description"),
                rs.getBoolean("reflection_enabled"), rs.getBoolean("tls_enabled"), rs.getString("tls_cert_path"),
                rs.getString("tls_key_path"), decryptJson(rs.getString("grpc_metadata_enc")),
                JSON.readValue(rs.getString("tags_json"), STRING_LIST), rs.getLong("timeout_ms"),
                rs.getLong("max_message_bytes"), rs.getBoolean("enabled"), Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"), rs.getString("owner_id"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private String encryptJson(JsonNode value) throws Exception {
        return value == null || value.isNull() || value.isEmpty() ? null : cipher.encrypt(JSON.writeValueAsString(value));
    }

    private JsonNode decryptJson(String value) throws Exception {
        return value == null || value.isBlank() ? null : JSON.readTree(cipher.decrypt(value));
    }
}
