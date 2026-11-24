package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

/** Single row mapping contract shared by the JDBC store and discovery snapshot. */
final class JdbcRegistryRowMapper {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private JdbcRegistryRowMapper() {}

    static GatewayRecord readGateway(ResultSet rs, SecretCipher secretCipher) throws Exception {
        String encrypted = rs.getString("add_headers_enc");
        Map<String, String> addHeaders = Map.of();
        if (encrypted != null && !encrypted.isBlank()) {
            addHeaders = JSON.readValue(secretCipher.decrypt(encrypted), STRING_MAP);
        }
        List<String> removeHeaders = JSON.readValue(rs.getString("remove_headers_json"), STRING_LIST);
        JsonNode oauthConfig = decryptedJson(rs.getString("oauth_config_enc"), secretCipher);
        return new GatewayRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("url"),
                rs.getString("transport"),
                rs.getString("auth_type"),
                oauthConfig,
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                addHeaders,
                removeHeaders,
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"),
                rs.getInt("tool_count"),
                rs.getInt("prompt_count"),
                rs.getInt("resource_count"),
                GatewayMode.parse(rs.getString("gateway_mode")));
    }

    static ToolRecord readTool(ResultSet rs) throws Exception {
        return new ToolRecord(
                rs.getString("id"),
                rs.getString("gateway_id"),
                rs.getString("name"),
                rs.getString("description"),
                parse(rs.getString("input_schema")),
                parseNullable(rs.getString("output_schema")),
                parseNullable(rs.getString("annotations")),
                parseNullable(rs.getString("meta")),
                parseNullable(rs.getString("descriptor_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static JsonNode decryptedJson(String encrypted, SecretCipher secretCipher) throws Exception {
        if (encrypted == null || encrypted.isBlank()) return null;
        return JSON.readTree(secretCipher.decrypt(encrypted));
    }

    private static JsonNode parse(String value) throws Exception {
        return JSON.readTree(value);
    }

    private static JsonNode parseNullable(String value) throws Exception {
        return value == null ? null : JSON.readTree(value);
    }
}
