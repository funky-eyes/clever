package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.llm.AnthropicPromptCache;
import icu.funkye.clever.llm.LlmCallerAccess;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmChatEnsemble;
import icu.funkye.clever.llm.LlmChatGuardrails;
import icu.funkye.clever.llm.LlmEffortMapping;
import icu.funkye.clever.llm.LlmExternalChatInspector;
import icu.funkye.clever.llm.LlmHeadroom;
import icu.funkye.clever.llm.LlmHealthPolicy;
import icu.funkye.clever.llm.LlmHealthStore;
import icu.funkye.clever.llm.LlmInstructionPolicy;
import icu.funkye.clever.llm.LlmModelNetworks;
import icu.funkye.clever.llm.LlmPassthroughMatch;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmProviderParameters;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmResourceTags;
import icu.funkye.clever.llm.LlmResponsesSurface;
import icu.funkye.clever.llm.LlmRetryPolicy;
import icu.funkye.clever.llm.LlmRoutingOptions;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmRoutingTags;
import icu.funkye.clever.llm.LlmSemanticChatCache;
import icu.funkye.clever.llm.LlmSemanticRouting;
import icu.funkye.clever.llm.LlmTargetTimeouts;
import icu.funkye.clever.llm.LlmWildcardAlias;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Every operation reads the shared primary; neither routing metadata nor secrets are cached. */
public final class JdbcLlmRegistry implements LlmRegistry, LlmCallerStore {
    private static final ObjectReader CHAT_GUARDRAILS = JsonMapper.builderWithJackson2Defaults()
            .build()
            .readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final String PROVIDER =
            """
            SELECT p.id,p.team_id,p.name,p.base_url,p.adapter,p.enabled,(p.secret_enc IS NOT NULL),p.version,p.resource_tags,p.request_parameters
            FROM clever_llm_provider p WHERE
            """;
    static final String TEAM_PROVIDER =
            """
            (p.team_id=? OR (p.team_id='@platform' AND EXISTS (
                SELECT 1 FROM clever_llm_model m JOIN clever_llm_model s ON s.id=m.catalog_model_id
                WHERE m.team_id=? AND s.team_id=p.team_id AND
                  (s.provider_id=p.id OR EXISTS (SELECT 1 FROM clever_llm_fallback f
                      WHERE f.team_id=s.team_id AND f.model_id=s.id AND f.provider_id=p.id)))))
            """;
    private static final String MODEL_SOURCE =
            " FROM clever_llm_model m LEFT JOIN clever_llm_model s ON s.id=m.catalog_model_id";
    private static final String MODEL_VERSION = "COALESCE(s.version,m.version)";
    private static final String MODEL_ENABLED = "m.enabled=TRUE AND (s.id IS NULL OR s.enabled=TRUE)";
    private static final String MODEL_NETWORKS = ",m.allowed_cidrs,s.allowed_cidrs";
    private static final String PROMPT_CACHE =
            "CASE WHEN s.id IS NULL THEN m.anthropic_prompt_cache ELSE s.anthropic_prompt_cache END";
    private static final String PASSTHROUGH_MATCH = "COALESCE(s.passthrough_match,m.passthrough_match)";
    private static final String MODEL =
            """
            SELECT m.id,m.team_id,m.name,COALESCE(s.provider_id,m.provider_id),COALESCE(s.provider_model,m.provider_model),
            """
                    + "(" + MODEL_ENABLED + ")," + MODEL_VERSION
                    + ",COALESCE(s.capability,m.capability),m.catalog_model_id," + PROMPT_CACHE
                    + MODEL_NETWORKS + "," + PASSTHROUGH_MATCH + MODEL_SOURCE + " WHERE m.team_id=?";
    private static final String PRIMARY = MODEL_SOURCE + " JOIN clever_llm_provider p"
            + " ON p.team_id=COALESCE(s.team_id,m.team_id) AND p.id=COALESCE(s.provider_id,m.provider_id)";
    private static final String BACKUP = MODEL_SOURCE + " JOIN clever_llm_fallback f"
            + " ON f.team_id=COALESCE(s.team_id,m.team_id) AND f.model_id=COALESCE(s.id,m.id) JOIN clever_llm_provider p"
            + " ON p.team_id=f.team_id AND p.id=f.provider_id";
    private static final String ELIGIBLE_TARGET = MODEL_ENABLED + " AND p.enabled=TRUE"
            + " AND p.secret_enc IS NOT NULL AND ("
            + " (p.adapter='openai' AND COALESCE(s.capability,m.capability) NOT IN ('video','fun_asr')) OR"
            + " (p.adapter='anthropic' AND COALESCE(s.capability,m.capability) IN ('chat','responses_bridge','responses_auto')) OR"
            + " (p.adapter='azure-openai' AND COALESCE(s.capability,m.capability) IN "
            + "('chat','chat_audio_input','chat_audio_output','embeddings','realtime','speech','transcription',"
            + "'translation','image_generation','image_editing','responses','responses_bridge','responses_auto','files','batch','fine_tuning')) OR"
            + " (p.adapter='azure-cohere' AND COALESCE(s.capability,m.capability) IN ('embeddings','rerank')) OR"
            + " (p.adapter='bedrock' AND COALESCE(s.capability,m.capability) IN ('chat','embeddings','rerank','responses_bridge','responses_auto')) OR"
            + " (p.adapter='vertex' AND COALESCE(s.capability,m.capability) IN ('chat','embeddings','gemini_generate','responses_bridge','responses_auto')) OR"
            + " (p.adapter='google' AND COALESCE(s.capability,m.capability) IN ('gemini_generate','embeddings')) OR"
            + " (p.adapter IN ('zhipuai','runwayml','alibaba','volcengine') AND COALESCE(s.capability,m.capability)='video') OR"
            + " (p.adapter IN ('alibaba','alibaba-cn') AND COALESCE(s.capability,m.capability)='fun_asr') OR"
            + " (p.adapter IN ('google','typesafe') AND COALESCE(s.capability,m.capability)='semantic_classifier') OR"
            + " (p.adapter IN ('typesafe','openrouter','azure-openai') AND COALESCE(s.capability,m.capability)='decisions') OR"
            + " (p.adapter IN ('cohere','jina') AND COALESCE(s.capability,m.capability)='rerank'))";
    private static final String ELIGIBLE = " WHERE m.team_id=? AND " + ELIGIBLE_TARGET;
    private static final String BY_ALIAS = ELIGIBLE + " AND m.name=?";
    private static final String GRANTED =
            """
             AND EXISTS (SELECT 1 FROM clever_llm_token_model g JOIN clever_api_token t ON t.jti=g.token_id
             JOIN clever_llm_scope owner_scope ON owner_scope.id=g.team_id
                         WHERE g.team_id=m.team_id AND g.model_id=m.id AND g.token_id=?
                           AND t.revoked_at IS NULL AND t.suspended=FALSE AND t.expires_at>?)
            """;
    private static final String ROUTING_STRATEGY = "COALESCE(s.routing_strategy,m.routing_strategy)";
    private static final String PRIMARY_WEIGHT = "COALESCE(s.primary_weight,m.primary_weight)";
    private static final String PRIMARY_PRIORITY_TIER = "COALESCE(s.primary_priority_tier,m.primary_priority_tier)";
    private static final String RETRY_POLICY = "CASE WHEN s.id IS NULL THEN m.retry_policy ELSE s.retry_policy END";
    private static final String HEALTH_POLICY = "CASE WHEN s.id IS NULL THEN m.health_policy ELSE s.health_policy END";
    private static final String HEALTH_COLUMNS =
            "," + HEALTH_POLICY + ",COALESCE(s.id,m.id),h.cooldown_until,h.recovery_until,CURRENT_TIMESTAMP(3)";
    private static final String ROUTE_HEALTH = " LEFT JOIN clever_llm_target_health h"
            + " ON h.model_id=COALESCE(s.id,m.id) AND h.provider_id=p.id"
            + " AND h.model_version=" + MODEL_VERSION + " AND h.provider_version=p.version";
    private static final String BACKGROUND_HEALTH = " LEFT JOIN clever_llm_background_health b"
            + " ON b.model_id=COALESCE(s.id,m.id) AND b.provider_id=p.id"
            + " AND b.model_version=" + MODEL_VERSION + " AND b.provider_version=p.version";
    private static final String ROUTE_COLUMNS =
            "SELECT m.id," + MODEL_VERSION + ",p.id,p.version,p.base_url,m.team_id,m.name,p.adapter,";
    private static final String ROUTE_CAPABILITY = ",COALESCE(s.capability,m.capability)";
    private static final String ROUTE_TAGS = ",CASE WHEN s.id IS NULL THEN m.routing_tags ELSE s.routing_tags END";
    private static final String ATTEMPT_TIMEOUTS =
            ",CASE WHEN s.id IS NULL THEN m.attempt_timeouts ELSE s.attempt_timeouts END";
    private static final String RESPONSES_SURFACES =
            ",CASE WHEN s.id IS NULL THEN m.responses_surfaces ELSE s.responses_surfaces END";
    private static final String EFFORT_MAPPINGS =
            ",CASE WHEN s.id IS NULL THEN m.effort_mappings ELSE s.effort_mappings END";
    private static final String INSTRUCTION_POLICIES =
            ",CASE WHEN s.id IS NULL THEN m.instruction_policies ELSE s.instruction_policies END";
    private static final String ROUTING_OPTIONS =
            ",CASE WHEN s.id IS NULL THEN m.routing_options ELSE s.routing_options END";
    private static final String PRIMARY_TARGET_NETWORKS =
            ",CASE WHEN s.id IS NULL THEN m.primary_allowed_cidrs ELSE s.primary_allowed_cidrs END";
    private static final String BACKUP_TARGET_NETWORKS = ",f.allowed_cidrs";
    private static final String PRIMARY_DEPLOYMENT = ",COALESCE(s.provider_model,m.provider_model)";
    private static final String PRIMARY_COLUMNS = ROUTE_COLUMNS + "0 AS priority," + ROUTING_STRATEGY + ","
            + PRIMARY_WEIGHT + "," + RETRY_POLICY
            + HEALTH_COLUMNS + PRIMARY_DEPLOYMENT + ROUTE_CAPABILITY + "," + PRIMARY_PRIORITY_TIER
            + " AS priority_tier" + ROUTE_TAGS + ATTEMPT_TIMEOUTS + MODEL_NETWORKS + PRIMARY_TARGET_NETWORKS
            + RESPONSES_SURFACES + EFFORT_MAPPINGS + ",b.unhealthy_until,b.checked_at,b.status_code"
            + INSTRUCTION_POLICIES + ROUTING_OPTIONS + ",b.due_at,b.lease_until";
    private static final String PRIMARY_TABLES = PRIMARY + ROUTE_HEALTH + BACKGROUND_HEALTH;
    private static final String ROUTE_PRIMARY = PRIMARY_COLUMNS + PRIMARY_TABLES + BY_ALIAS;
    private static final String BACKUP_COLUMNS = ROUTE_COLUMNS + "f.priority AS priority," + ROUTING_STRATEGY
            + ",f.target_weight," + RETRY_POLICY
            + HEALTH_COLUMNS + ",f.provider_model" + ROUTE_CAPABILITY + ",f.priority_tier" + ROUTE_TAGS
            + ATTEMPT_TIMEOUTS + MODEL_NETWORKS + BACKUP_TARGET_NETWORKS + RESPONSES_SURFACES + EFFORT_MAPPINGS
            + ",NULL,NULL,NULL" + INSTRUCTION_POLICIES + ROUTING_OPTIONS + ",NULL,NULL";
    private static final String BACKUP_TABLES = BACKUP + ROUTE_HEALTH;
    private static final String ROUTE_BACKUP = BACKUP_COLUMNS + BACKUP_TABLES + BY_ALIAS;
    private static final String ROUTE_ORDER = " ORDER BY priority_tier DESC,priority";
    private static final String ROUTES = ROUTE_PRIMARY + " UNION ALL " + ROUTE_BACKUP + ROUTE_ORDER;
    private static final String GRANTED_ROUTES =
            ROUTE_PRIMARY + GRANTED + " UNION ALL " + ROUTE_BACKUP + GRANTED + ROUTE_ORDER;
    private static final String WILDCARD_MATCH =
            """
            POSITION('*' IN name)>0 AND CHAR_LENGTH(%1$s)>=CHAR_LENGTH(name)-1
              AND LEFT(%1$s,POSITION('*' IN name)-1)=LEFT(name,POSITION('*' IN name)-1)
              AND RIGHT(%1$s,CHAR_LENGTH(name)-POSITION('*' IN name))=RIGHT(name,CHAR_LENGTH(name)-POSITION('*' IN name))
            """;
    private static final String WILDCARD_REGISTRATIONS = "SELECT name FROM clever_llm_model WHERE team_id=? AND "
            + WILDCARD_MATCH.formatted("?") + " ORDER BY CHAR_LENGTH(name) DESC,name";
    private static final String CONCRETE_ALIAS = " AND m.name NOT LIKE '%*%'";
    private static final String VERIFY_COLUMNS = "SELECT m.id,m.team_id,m.name,p.id,";
    private static final String VERIFY_META =
            ",m.enabled," + MODEL_VERSION + ",COALESCE(s.capability,m.capability),p.adapter,p.secret_enc,p.base_url,"
                    + PROMPT_CACHE + ",p.resource_tags,p.team_id,p.primary_account_tags";
    private static final String VERSIONS = " AND m.id=? AND " + MODEL_VERSION + "=? AND p.id=? AND p.version=?";
    private static final int VERIFIED_ACCOUNT_FIRST_COLUMN = 21;
    private static final String VERIFIED_MEMBER =
            """
            ,(SELECT tm.user_id FROM clever_team_member tm JOIN clever_user owner ON owner.id=tm.user_id
                WHERE tm.team_id=m.team_id AND tm.user_id=? AND owner.enabled=TRUE)
            """;

    private final DataSource db;
    private final SecretCipher cipher;
    private final LlmHealthStore health;

    public JdbcLlmRegistry(DataSource db, SecretCipher cipher) {
        this.db = db;
        this.cipher = cipher;
        this.health = new JdbcLlmHealthStore(db);
    }

    boolean usesDataSource(DataSource candidate) {
        return db == candidate;
    }

    boolean sharesCipher(JdbcLlmProviderAccountStore accounts) {
        return accounts.usesCipher(cipher);
    }

    @Override
    public LlmHealthStore healthStore() {
        return health;
    }

    @Override
    public List<Provider> providers(String team, String after, int limit) throws SQLException {
        String page = " AND p.id>? ORDER BY p.id LIMIT ?";
        if (PLATFORM.equals(team))
            return query(PROVIDER + "p.team_id=?" + page, JdbcLlmRegistry::readProvider, team, after, limit);
        return query(PROVIDER + TEAM_PROVIDER + page, JdbcLlmRegistry::readProvider, team, team, after, limit);
    }

    @Override
    public boolean hasOwnedProvider(String team) throws SQLException {
        return !query("SELECT id FROM clever_llm_provider WHERE team_id=? LIMIT 1", row -> row.getString(1), team)
                .isEmpty();
    }

    @Override
    public Optional<Provider> provider(String team, String id) throws SQLException {
        var rows = PLATFORM.equals(team)
                ? query(PROVIDER + "p.team_id=? AND p.id=?", JdbcLlmRegistry::readProvider, team, id)
                : query(PROVIDER + TEAM_PROVIDER + " AND p.id=?", JdbcLlmRegistry::readProvider, team, team, id);
        return rows.stream().findFirst();
    }

    private static Provider readProvider(ResultSet row) throws SQLException {
        return new Provider(
                row.getString(1),
                row.getString(2),
                row.getString(3),
                row.getString(4),
                row.getString(5),
                row.getBoolean(6),
                row.getBoolean(7),
                row.getLong(8),
                LlmResourceTags.fromStorage(row.getString(9)),
                providerParameters(row.getString(10), row.getString(5)));
    }

    private static LlmProviderParameters providerParameters(String value, String adapter) throws SQLException {
        try {
            var parameters = LlmProviderParameters.fromStorage(value);
            parameters.requireAdapter(adapter);
            return parameters;
        } catch (RuntimeException invalid) {
            throw new SQLException("Invalid stored provider request parameters");
        }
    }

    @Override
    public void createProvider(Provider p, String secret) throws SQLException {
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                prepareWriteScope(c, p.teamId());
                try (var s = prepare(
                        c,
                        """
                        INSERT INTO clever_llm_provider(id,team_id,name,base_url,adapter,enabled,secret_enc,version,resource_tags,request_parameters)
                        VALUES(?,?,?,?,?,?,?,0,?,?)
                        """,
                        p.id(),
                        p.teamId(),
                        p.name(),
                        p.baseUrl(),
                        p.adapter(),
                        p.enabled(),
                        cipher.encrypt(secret),
                        LlmResourceTags.toStorage(p.tags()),
                        p.requestParameters().toStorage())) {
                    s.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && constraintViolation(sql)) throw new Conflict();
                throw e;
            }
        }
    }

    @Override
    public void updateProvider(Provider p, boolean replaceSecret, String secret) throws SQLException {
        if (replaceSecret) {
            write(
                    """
                    UPDATE clever_llm_provider SET name=?,base_url=?,enabled=?,secret_enc=?,resource_tags=?,request_parameters=?,version=version+1
                    WHERE team_id=? AND id=? AND version=?
                    """,
                    p.name(),
                    p.baseUrl(),
                    p.enabled(),
                    cipher.encrypt(secret),
                    LlmResourceTags.toStorage(p.tags()),
                    p.requestParameters().toStorage(),
                    p.teamId(),
                    p.id(),
                    p.version());
        } else {
            // A retained credential may only be sent to its original configured endpoint.
            write(
                    """
                    UPDATE clever_llm_provider SET name=?,base_url=CASE WHEN secret_enc IS NULL THEN ? ELSE base_url END,enabled=?,resource_tags=?,request_parameters=?,version=version+1
                    WHERE team_id=? AND id=? AND version=? AND (base_url=? OR secret_enc IS NULL)
                    """,
                    p.name(),
                    p.baseUrl(),
                    p.enabled(),
                    LlmResourceTags.toStorage(p.tags()),
                    p.requestParameters().toStorage(),
                    p.teamId(),
                    p.id(),
                    p.version(),
                    p.baseUrl());
        }
    }

    @Override
    public void deleteProvider(String team, String id, long version) throws SQLException {
        // Lock the parent first so a concurrent FK insert cannot attach an alias during removal.
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var lock = prepare(
                                c,
                                "SELECT id FROM clever_llm_provider WHERE team_id=? AND id=? AND version=? FOR UPDATE",
                                team,
                                id,
                                version);
                        var rows = lock.executeQuery()) {
                    if (!rows.next()) throw new Conflict();
                }
                try (var delete = prepare(
                        c,
                        """
                        DELETE FROM clever_llm_provider WHERE team_id=? AND id=? AND NOT EXISTS
                        (SELECT 1 FROM clever_llm_model WHERE team_id=? AND provider_id=?) AND NOT EXISTS
                        (SELECT 1 FROM clever_llm_fallback WHERE team_id=? AND provider_id=?)
                        """,
                        team,
                        id,
                        team,
                        id,
                        team,
                        id)) {
                    if (delete.executeUpdate() != 1) throw new Conflict();
                }
                try (var quota =
                        prepare(c, "DELETE FROM clever_llm_quota WHERE scope_kind='TARGET' AND target_id=?", id)) {
                    quota.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Override
    public List<Model> models(String team, String after, int limit) throws SQLException {
        return query(
                MODEL + " AND m.id>? ORDER BY m.id LIMIT ?", JdbcLlmRegistry::readModelProjection, team, after, limit);
    }

    @Override
    public Optional<Model> model(String team, String id) throws SQLException {
        return query(MODEL + " AND m.id=?", JdbcLlmRegistry::readModelProjection, team, id).stream()
                .findFirst();
    }

    @Override
    public ChatPolicy chatPolicy(String team, String modelId) throws SQLException {
        try (var connection = db.getConnection()) {
            return chatPolicy(connection, team, modelId);
        }
    }

    private static final String POLICY_COLUMNS =
            """
                SELECT team_id,id,chat_policy_version,chat_guardrails,chat_cache_ttl_seconds,
                       chat_external_guardrails,chat_inspector_secret_enc,chat_semantic_cache,
                       chat_semantic_routing,chat_ensemble,chat_headroom,chat_headroom_secret_enc,chat_cache_backend,
                       chat_cache_scope
                FROM clever_llm_model
                """;

    ChatPolicy chatPolicy(Connection connection, String team, String modelId) throws SQLException {
        var policies = query(
                connection,
                POLICY_COLUMNS + " WHERE team_id=? AND id=?",
                row -> {
                    if (!team.equals(row.getString(1)) || !modelId.equals(row.getString(2))) throw new Conflict();
                    return readChatPolicy(row, team, modelId);
                },
                team,
                modelId);
        if (policies.isEmpty()) throw new Conflict();
        return policies.getFirst();
    }

    private ChatPolicy readChatPolicy(ResultSet row, String team, String modelId) throws SQLException {
        try {
            String guardrails = row.getString(4);
            String externalJson = row.getString(6);
            var external = externalJson == null
                    ? null
                    : LlmExternalChatInspector.Config.parse(CHAT_GUARDRAILS.readValue(externalJson));
            String sealed = row.getString(7);
            String credential = sealed == null
                    ? null
                    : cipher.open(inspectorContext(team, modelId, external), sealed)
                            .orElseThrow(() -> new SQLException("Invalid stored external guardrail credential"));
            String semanticJson = row.getString(8);
            String routingJson = row.getString(9);
            String ensembleJson = row.getString(10);
            return new ChatPolicy(
                    row.getLong(3),
                    guardrails == null ? null : LlmChatGuardrails.Policy.parse(CHAT_GUARDRAILS.readValue(guardrails)),
                    row.getInt(5),
                    external,
                    credential,
                    semanticJson == null
                            ? null
                            : LlmSemanticChatCache.Settings.parse(CHAT_GUARDRAILS.readValue(semanticJson)),
                    routingJson == null
                            ? null
                            : LlmSemanticRouting.Settings.parse(CHAT_GUARDRAILS.readValue(routingJson)),
                    ensembleJson == null
                            ? null
                            : LlmChatEnsemble.Settings.parse(CHAT_GUARDRAILS.readValue(ensembleJson)),
                    readHeadroom(team, modelId, row.getString(11), row.getString(12)),
                    CacheBackend.fromWireName(row.getString(13)),
                    CacheScope.fromWireName(row.getString(14)));
        } catch (RuntimeException invalid) {
            throw new SQLException("Invalid stored Chat policy");
        }
    }

    @Override
    public ChatPolicy replaceChatPolicy(String team, String modelId, ChatPolicy policy) throws SQLException {
        return replaceChatPolicy(team, modelId, policy, null);
    }

    @Override
    public ChatPolicy replaceChatPolicy(Model expectedModel, ChatPolicy policy) throws SQLException {
        return replaceChatPolicy(expectedModel.teamId(), expectedModel.id(), policy, expectedModel);
    }

    private ChatPolicy replaceChatPolicy(String team, String modelId, ChatPolicy policy, Model expectedModel)
            throws SQLException {
        if (chatPolicy(team, modelId).version() != policy.version() || policy.version() == Long.MAX_VALUE)
            throw new Conflict();
        var saved = new ChatPolicy(
                policy.version() + 1,
                policy.guardrails(),
                policy.cacheTtlSeconds(),
                policy.externalGuardrails(),
                policy.inspectorCredential(),
                policy.semanticCache(),
                policy.semanticRouting(),
                policy.ensemble(),
                policy.headroom(),
                policy.cacheBackend(),
                policy.cacheScope());
        String sealed = saved.inspectorCredential() == null
                ? null
                : cipher.seal(inspectorContext(team, modelId, saved.externalGuardrails()), saved.inspectorCredential());
        String sealedHeadroom = saved.headroom() == null || saved.headroom().credential() == null
                ? null
                : cipher.seal(
                        headroomContext(team, modelId, saved.headroom().config()),
                        saved.headroom().credential());
        try (var connection = db.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (expectedModel != null) lockChatRoutingVersion(connection, expectedModel);
                updateChatPolicy(connection, team, modelId, policy.version(), saved, sealed, sealedHeadroom);
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                if (failure instanceof SQLException sql && constraintViolation(sql)) throw new Conflict();
                throw failure;
            }
        }
        return saved;
    }

    private static void lockChatRoutingVersion(Connection connection, Model expected) throws SQLException {
        String sourceId = expected.catalogModelId();
        // Lock the catalog source before its grant, following the same order as a cascading source update.
        if (sourceId != null) lockChatModel(connection, PLATFORM, sourceId, null, expected.version());
        lockChatModel(
                connection, expected.teamId(), expected.id(), sourceId, sourceId == null ? expected.version() : null);
    }

    private static void lockChatModel(Connection connection, String team, String id, String sourceId, Long version)
            throws SQLException {
        try (var select = prepare(
                        connection,
                        """
                        SELECT team_id,id,catalog_model_id,version
                        FROM clever_llm_model WHERE team_id=? AND id=? FOR UPDATE
                        """,
                        team,
                        id);
                var row = select.executeQuery()) {
            if (!row.next()
                    || !team.equals(row.getString(1))
                    || !id.equals(row.getString(2))
                    || !Objects.equals(sourceId, row.getString(3))
                    || (version != null && version != row.getLong(4))) throw new Conflict();
        }
    }

    private static void updateChatPolicy(
            Connection connection,
            String team,
            String modelId,
            long expectedVersion,
            ChatPolicy saved,
            String sealed,
            String sealedHeadroom)
            throws SQLException {
        try (var update = prepare(
                connection,
                """
                UPDATE clever_llm_model
                SET chat_policy_version=?,chat_guardrails=?,chat_cache_ttl_seconds=?,
                    chat_external_guardrails=?,chat_inspector_secret_enc=?,chat_semantic_cache=?,
                    chat_semantic_routing=?,chat_ensemble=?,chat_headroom=?,chat_headroom_secret_enc=?,chat_cache_backend=?,
                    chat_cache_scope=?
                WHERE team_id=? AND id=? AND chat_policy_version=?
                """,
                saved.version(),
                saved.guardrails() == null ? null : saved.guardrails().toJson().toString(),
                saved.cacheTtlSeconds(),
                saved.externalGuardrails() == null
                        ? null
                        : saved.externalGuardrails().toJson().toString(),
                sealed,
                saved.semanticCache() == null
                        ? null
                        : saved.semanticCache().toJson().toString(),
                saved.semanticRouting() == null
                        ? null
                        : saved.semanticRouting().toJson().toString(),
                saved.ensemble() == null ? null : saved.ensemble().toJson().toString(),
                saved.headroom() == null
                        ? null
                        : saved.headroom().config().toJson().toString(),
                sealedHeadroom,
                saved.cacheBackend().wireName(),
                saved.cacheScope().wireName(),
                team,
                modelId,
                expectedVersion)) {
            if (update.executeUpdate() != 1) throw new Conflict();
        }
    }

    private LlmHeadroom.Policy readHeadroom(String team, String modelId, String json, String sealed)
            throws SQLException {
        if (json == null) {
            if (sealed != null) throw new SQLException("Invalid stored Headroom configuration");
            return null;
        }
        var config = LlmHeadroom.Config.parse(CHAT_GUARDRAILS.readValue(json));
        String credential = sealed == null
                ? null
                : cipher.open(headroomContext(team, modelId, config), sealed)
                        .orElseThrow(() -> new SQLException("Invalid stored Headroom credential"));
        return new LlmHeadroom.Policy(config, credential);
    }

    private static String headroomContext(String team, String modelId, LlmHeadroom.Config config) {
        return "llm-chat-headroom:" + team + ":" + modelId + ":" + config.apiBase();
    }

    private static String inspectorContext(String team, String modelId, LlmExternalChatInspector.Config external) {
        if (external == null) throw new IllegalArgumentException("External guardrail configuration is required");
        return "llm-chat-inspector:" + team + ":" + modelId + ":" + external.credentialScope();
    }

    private static Model readModelProjection(ResultSet row) throws SQLException {
        return readModel(
                row,
                row.getString(3),
                row.getString(5),
                row.getString(9),
                row.getString(10),
                Map.of(),
                null,
                Map.of(),
                null,
                LlmModelNetworks.fromStorage(row.getString(11), row.getString(12)),
                LlmPassthroughMatch.fromStorage(row.getString(13)),
                LlmProviderParameters.NONE);
    }

    private static Model readModel(
            ResultSet row,
            String name,
            String providerModel,
            String catalogModelId,
            String cachePolicy,
            Map<String, String> tags,
            String accountId,
            Map<String, String> accountTags,
            String memberId,
            LlmModelNetworks networks,
            LlmPassthroughMatch passthroughMatch,
            LlmProviderParameters requestParameters)
            throws SQLException {
        return new Model(
                row.getString(1),
                row.getString(2),
                name,
                row.getString(4),
                providerModel,
                row.getBoolean(6),
                row.getLong(7),
                Capability.fromWireName(row.getString(8)),
                catalogModelId,
                AnthropicPromptCache.fromStorage(cachePolicy),
                tags,
                accountId,
                accountTags,
                memberId,
                networks,
                passthroughMatch,
                requestParameters);
    }

    private static String cacheValue(Model model) {
        var cache = model.anthropicPromptCache();
        return cache == null ? null : cache.storageValue();
    }

    private static String passthroughValue(Model model) {
        var match = model.passthroughMatch();
        return match == null ? null : match.storageValue();
    }

    @Override
    public void createModel(Model m) throws SQLException {
        write(
                """
                INSERT INTO clever_llm_model(id,team_id,name,provider_id,provider_model,enabled,version,capability,
                                             anthropic_prompt_cache,allowed_cidrs,passthrough_match)
                VALUES(?,?,?,?,?,?,0,?,?,?,?)
                """,
                m.id(),
                m.teamId(),
                m.name(),
                m.providerId(),
                m.providerModel(),
                m.enabled(),
                m.capability().wireName(),
                cacheValue(m),
                m.networks().storageValue(),
                passthroughValue(m));
    }

    @Override
    public void updateModel(Model m) throws SQLException {
        write(
                """
                UPDATE clever_llm_model SET provider_id=?,provider_model=?,enabled=?,capability=?,
                                            anthropic_prompt_cache=?,allowed_cidrs=?,passthrough_match=?,version=version+1
                WHERE team_id=? AND id=? AND version=? AND catalog_model_id IS NULL AND NOT EXISTS
                  (SELECT 1 FROM clever_llm_fallback WHERE team_id=? AND model_id=? AND provider_id=?)
                """,
                m.providerId(),
                m.providerModel(),
                m.enabled(),
                m.capability().wireName(),
                cacheValue(m),
                m.networks().storageValue(),
                passthroughValue(m),
                m.teamId(),
                m.id(),
                m.version(),
                m.teamId(),
                m.id(),
                m.providerId());
    }

    @Override
    public void deleteModel(String team, String id, long version) throws SQLException {
        write(
                "DELETE FROM clever_llm_model WHERE team_id=? AND id=? AND version=? AND catalog_model_id IS NULL",
                team,
                id,
                version);
    }

    @Override
    public void grantModel(String modelId, String team) throws SQLException {
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (PLATFORM.equals(team)) throw new NoSuchElementException();
                prepareWriteScope(c, team);
                try (var s = prepare(
                        c,
                        """
                        INSERT INTO clever_llm_model
                          (id,team_id,name,provider_model,enabled,version,capability,catalog_model_id)
                        SELECT ?,?,name,'',TRUE,0,capability,id
                        FROM clever_llm_model WHERE team_id=? AND id=?
                        """,
                        UUID.randomUUID().toString(),
                        team,
                        PLATFORM,
                        modelId)) {
                    if (s.executeUpdate() != 1) throw new NoSuchElementException();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && constraintViolation(sql)) throw new Conflict();
                throw e;
            }
        }
    }

    @Override
    public void revokeModel(String modelId, String team) throws SQLException {
        write("DELETE FROM clever_llm_model WHERE team_id=? AND catalog_model_id=?", team, modelId);
    }

    @Override
    public List<String> modelTeams(String modelId, String after, int limit) throws SQLException {
        return query(
                """
                SELECT team_id FROM clever_llm_model
                WHERE catalog_model_id=? AND team_id>? ORDER BY team_id LIMIT ?
                """,
                r -> r.getString(1),
                modelId,
                after,
                limit);
    }

    /**
     * Call only as the first operation in a registry or quota write. Direct admission and
     * deferred settlement take the team lock after scope or quota rows. Reuse an existing
     * scope without holding its parent while waiting for those rows.
     */
    static void prepareWriteScope(Connection c, String team) throws SQLException {
        if (PLATFORM.equals(team) || existingTeamScope(c, team)) return;
        if (ensureTeamScope(c, team)) return;
        // Another creator won. No mutation has run, release the initialization lock before proceeding.
        c.rollback();
        if (!existingTeamScope(c, team)) throw new NoSuchElementException();
    }

    private static boolean existingTeamScope(Connection c, String team) throws SQLException {
        try (var s = c.prepareStatement(
                """
                SELECT s.id,s.team_id,t.id FROM clever_llm_scope s
                LEFT JOIN clever_team t ON t.id=s.team_id WHERE s.id=?
                """)) {
            s.setString(1, team);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) return false;
                if (!team.equals(rows.getString(1))
                        || !team.equals(rows.getString(2))
                        || !team.equals(rows.getString(3))) throw new NoSuchElementException();
                return true;
            }
        }
    }

    static boolean ensureTeamScope(Connection c, String team) throws SQLException {
        try (var s = prepare(c, "SELECT id FROM clever_team WHERE id=? FOR UPDATE", team);
                var r = s.executeQuery()) {
            if (!r.next() || !team.equals(r.getString(1))) throw new NoSuchElementException();
        }
        try (var s = prepare(
                c,
                """
                INSERT INTO clever_llm_scope(id,team_id)
                SELECT ?,? WHERE NOT EXISTS (SELECT 1 FROM clever_llm_scope WHERE id=?)
                """,
                team,
                team,
                team)) {
            return s.executeUpdate() == 1;
        }
    }

    @Override
    public Route resolve(String team, String alias) throws SQLException {
        return resolveRoute(null, team, alias);
    }

    @Override
    public Route resolveGranted(String tokenId, String team, String alias) throws SQLException {
        return resolveRoute(java.util.Objects.requireNonNull(tokenId), team, alias);
    }

    private Route resolveRoute(String tokenId, String team, String alias) throws SQLException {
        var candidates = loadRoutes(tokenId, team, alias);
        if (!candidates.isEmpty()) return candidates.getFirst();
        if (tokenId != null) throw new LlmCallerAccess.Denied();
        throw new Conflict();
    }

    @Override
    public List<Route> candidates(String tokenId, String team, String alias) throws SQLException {
        return loadRoutes(java.util.Objects.requireNonNull(tokenId), team, alias);
    }

    @Override
    public Optional<PassthroughMount> passthroughMount(String team, String host, String path) throws SQLException {
        try (var c = db.getConnection()) {
            return passthroughMount(c, team, host, path);
        }
    }

    private static final String PASSTHROUGH_MOUNTS = "SELECT m.id,m.name," + MODEL_VERSION + "," + PASSTHROUGH_MATCH
            + ",m.team_id" + MODEL_SOURCE
            + " WHERE " + MODEL_ENABLED
            + " AND COALESCE(s.capability,m.capability)='passthrough' AND " + PASSTHROUGH_MATCH + " IS NOT NULL";

    private static PassthroughMount readMount(ResultSet row) throws SQLException {
        return new PassthroughMount(
                row.getString(1), row.getString(2), row.getLong(3), LlmPassthroughMatch.fromStorage(row.getString(4)));
    }

    static Map<String, List<PassthroughMount>> snapshotMounts(Connection c) throws SQLException {
        var mounts = new java.util.HashMap<String, List<PassthroughMount>>();
        try (var s = c.prepareStatement(PASSTHROUGH_MOUNTS + " ORDER BY m.team_id,m.id");
                var rows = s.executeQuery()) {
            while (rows.next()) {
                mounts.computeIfAbsent(rows.getString(5), ignored -> new ArrayList<>())
                        .add(readMount(rows));
            }
        }
        mounts.replaceAll((team, values) -> List.copyOf(values));
        return mounts;
    }

    static List<PassthroughMount> passthroughMounts(Connection c, String team) throws SQLException {
        var mounts = new ArrayList<PassthroughMount>();
        try (var s = prepare(c, PASSTHROUGH_MOUNTS + " AND m.team_id=? ORDER BY m.id", team);
                var rows = s.executeQuery()) {
            while (rows.next()) mounts.add(readMount(rows));
        }
        return List.copyOf(mounts);
    }

    static Optional<PassthroughMount> passthroughMount(Connection c, String team, String host, String path)
            throws SQLException {
        PassthroughMount winner = null;
        for (var mount : passthroughMounts(c, team)) {
            if (!mount.match().matches(host, path)) continue;
            if (winner != null && mount.match().compareSpecificity(winner.match()) <= 0) continue;
            winner = mount;
        }
        return Optional.ofNullable(winner);
    }

    @Override
    public List<LlmHealthStore.Status> targetHealth(String team, String alias, long modelVersion) throws SQLException {
        return loadRoutes(null, team, alias).stream()
                .filter(route -> route.modelVersion() == modelVersion && route.health() != null)
                .map(route -> new LlmHealthStore.Status(
                        route.providerId(),
                        route.health().phase(),
                        route.health().background()))
                .toList();
    }

    @Override
    public List<LlmHealthStore.Status> targetHealth(
            String team, String alias, long modelVersion, icu.funkye.clever.llm.LlmLocalHealthStore local)
            throws SQLException {
        return loadRoutes(null, team, alias).stream()
                .filter(route -> route.modelVersion() == modelVersion && route.health() != null)
                .map(route -> new LlmHealthStore.Status(
                        route.providerId(),
                        local.managementPhase(route.health().target()),
                        local.background(route.health().target())))
                .toList();
    }

    @Override
    public List<Route> dueBackgroundHealthTargets(int limit) throws SQLException {
        if (limit < 1 || limit > 4) throw new IllegalArgumentException("Invalid background health batch size");
        var due = new ArrayList<Route>(limit);
        for (var target : new JdbcLlmBackgroundHealth(db).due(limit)) {
            for (var route : loadRoutes(null, target.team(), target.alias())) {
                if (route.priority() == 0
                        && route.capability() == Capability.CHAT
                        && route.adapter().equals("openai")
                        && route.health() != null
                        && route.health().target().policy().background() != null) due.add(route);
            }
        }
        return due;
    }

    private List<Route> loadRoutes(String tokenId, String team, String alias) throws SQLException {
        try (var c = db.getConnection()) {
            return loadRoutes(c, tokenId, team, alias, true);
        }
    }

    /** Reads route and grant data within the caller's existing transaction. */
    static List<Route> loadRoutes(Connection c, String tokenId, String team, String alias) throws SQLException {
        // Snapshots compare full routes for policy changes. Keep direct JDBC countdowns out.
        return loadRoutes(c, tokenId, team, alias, false);
    }

    private static List<Route> loadRoutes(Connection c, String tokenId, String team, String alias, boolean direct)
            throws SQLException {
        var exact = loadRegisteredRoutes(c, tokenId, team, alias, alias, null, direct);
        if (!exact.isEmpty() || !LlmWildcardAlias.concrete(alias)) return exact;
        String registration = registrationFor(c, team, alias);
        if (registration == null || registration.equals(alias)) return List.of();
        return loadRegisteredRoutes(
                c, tokenId, team, alias, registration, LlmWildcardAlias.capture(registration, alias), direct);
    }

    private static String registrationFor(Connection c, String team, String alias) throws SQLException {
        // Ineligible exact rows also shadow patterns. Select before testing grants or provider eligibility.
        try (var s = prepare(c, "SELECT name FROM clever_llm_model WHERE team_id=? AND name=?", team, alias);
                var r = s.executeQuery()) {
            if (r.next() && alias.equals(r.getString(1))) return alias;
        }
        try (var s = prepare(c, WILDCARD_REGISTRATIONS, team, alias, alias, alias);
                var r = s.executeQuery()) {
            while (r.next()) {
                String pattern = r.getString(1);
                // Java's case-sensitive check is authoritative across database collations.
                if (LlmWildcardAlias.capture(pattern, alias) != null) return pattern;
            }
        }
        return null;
    }

    private static List<Route> loadRegisteredRoutes(
            Connection c,
            String tokenId,
            String team,
            String alias,
            String registration,
            String capture,
            boolean direct)
            throws SQLException {
        try (var ps = c.prepareStatement(tokenId == null ? ROUTES : GRANTED_ROUTES)) {
            int i = 1;
            long now = Instant.now().getEpochSecond();
            for (int branch = 0; branch < 2; branch++) {
                ps.setString(i++, team);
                ps.setString(i++, registration);
                if (tokenId != null) {
                    ps.setString(i++, tokenId);
                    ps.setLong(i++, now);
                }
            }
            ps.setMaxRows(1 + MAX_FALLBACKS);
            try (var rows = ps.executeQuery()) {
                var result = new java.util.ArrayList<Route>(1 + MAX_FALLBACKS);
                while (rows.next()) {
                    if (team.equals(rows.getString(6)) && registration.equals(rows.getString(7))) {
                        Route route = readRoute(rows, team, alias, registration, capture, direct);
                        if (route != null) result.add(route);
                    }
                }
                return result;
            }
        }
    }

    private static Route readRoute(
            ResultSet rows, String team, String alias, String registration, String capture, boolean direct)
            throws SQLException {
        String deployment = rows.getString(18);
        var capability = Capability.fromWireName(rows.getString(19));
        String adapter = rows.getString(8);
        if (capture != null) {
            if (rows.getInt(9) != 0 || capability == Capability.PASSTHROUGH) return null;
            deployment = LlmWildcardAlias.upstream(deployment, capture);
            if (deployment == null
                    || deployment.isBlank()
                    || !LlmRegistry.supportsModel(adapter, capability, deployment)) return null;
        }
        var storedOptions = rows.getString(32);
        return new Route(
                team,
                alias,
                rows.getString(1),
                rows.getLong(2),
                rows.getString(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(9),
                adapter,
                RoutingStrategy.fromWireName(rows.getString(10)),
                rows.getInt(11),
                retryPolicy(rows.getString(12)),
                readHealth(rows, storedOptions, direct),
                deployment,
                capability,
                rows.getInt(20),
                routingTags(rows.getString(21)),
                registration,
                attemptTimeouts(rows.getString(22)).select(rows.getInt(9), rows.getString(3)),
                LlmModelNetworks.fromStorage(rows.getString(23), rows.getString(24), rows.getString(25)),
                responsesSurfaces(rows.getString(26)).select(rows.getInt(9), rows.getString(3)),
                effortMappings(rows.getString(27)).select(rows.getInt(9), rows.getString(3)),
                instructionPolicies(rows.getString(31)).select(rows.getInt(9), rows.getString(3)),
                routingOptions(storedOptions));
    }

    // The first 34 columns are exactly the single-route projection. Read credentials from the same
    // eligible row, so a fallback can never borrow a primary credential or a different model version.
    private static final String SNAPSHOT_FIELDS = ",p.secret_enc," + PROMPT_CACHE
            + ",p.resource_tags,p.team_id,p.primary_account_tags," + PASSTHROUGH_MATCH + ",p.request_parameters";

    record SnapshotTarget(Route route, CapturedRoute captured) {}

    Map<String, List<SnapshotTarget>> snapshotTargets(Connection c, List<String> ids) throws SQLException {
        var targets = new java.util.LinkedHashMap<String, List<SnapshotTarget>>();
        String eligible = " WHERE m.id IN (" + placeholders(ids.size()) + ") AND " + ELIGIBLE_TARGET;
        String sql = PRIMARY_COLUMNS + SNAPSHOT_FIELDS + PRIMARY_TABLES + eligible + " UNION ALL " + BACKUP_COLUMNS
                + SNAPSHOT_FIELDS + BACKUP_TABLES + eligible + ROUTE_ORDER;
        try (var stmt = c.prepareStatement(sql)) {
            int n = 1;
            for (int branch = 0; branch < 2; branch++) for (String id : ids) stmt.setString(n++, id);
            try (var r = stmt.executeQuery()) {
                while (r.next()) {
                    String id = r.getString(1), team = r.getString(6), name = r.getString(7);
                    var group = targets.computeIfAbsent(id, ignored -> new ArrayList<>());
                    if (group.size() >= 1 + MAX_FALLBACKS) continue;
                    Route route = readRoute(r, team, name, name, null, false);
                    String secret = cipher.decrypt(r.getString(35));
                    if (secret == null) throw new Conflict();
                    boolean platform =
                            PLATFORM.equals(r.getString(38)) && LlmProviderAccountStore.supports(route.adapter());
                    var model = new Model(
                            id,
                            team,
                            name,
                            route.providerId(),
                            route.providerModel(),
                            true,
                            route.modelVersion(),
                            route.capability(),
                            null,
                            AnthropicPromptCache.fromStorage(r.getString(36)),
                            LlmResourceTags.fromStorage(r.getString(37)),
                            platform ? route.providerId() : null,
                            platform ? LlmResourceTags.fromStorage(r.getString(39)) : Map.of(),
                            null,
                            route.networks(),
                            LlmPassthroughMatch.fromStorage(r.getString(40)),
                            providerParameters(r.getString(41), route.adapter()));
                    group.add(new SnapshotTarget(route, new CapturedRoute(model, route.adapter(), secret)));
                }
            }
        }
        return targets;
    }

    Map<String, ChatPolicy> snapshotPolicies(Connection c, Map<String, List<SnapshotTarget>> targets)
            throws SQLException {
        if (targets.isEmpty()) return Map.of();
        var policies = new java.util.HashMap<String, ChatPolicy>();
        try (var s = prepare(
                        c,
                        POLICY_COLUMNS + " WHERE id IN (" + placeholders(targets.size()) + ")",
                        targets.keySet().toArray());
                var r = s.executeQuery()) {
            while (r.next()) {
                String team = r.getString(1), id = r.getString(2);
                var group = targets.get(id);
                if (group == null || !team.equals(group.getFirst().route().teamId())) throw new Conflict();
                policies.put(id, readChatPolicy(r, team, id));
            }
        }
        if (policies.size() != targets.size()) throw new Conflict();
        return policies;
    }

    private static String placeholders(int size) {
        return String.join(",", java.util.Collections.nCopies(size, "?"));
    }

    @Override
    public java.util.Map<String, LlmRoutingSignal> routingSignals(
            List<Route> routes, LlmRoutingSignal.Kind kind, boolean streaming) throws SQLException {
        return JdbcLlmRoutingSignals.read(db, routes, kind, streaming);
    }

    private static LlmHealthStore.Candidate readHealth(ResultSet row, String storedOptions, boolean direct)
            throws SQLException {
        var policy = healthPolicy(row.getString(13), storedOptions);
        if (policy == null) return null;
        var target =
                new LlmHealthStore.Target(row.getString(14), row.getLong(2), row.getString(3), row.getLong(4), policy);
        long now = row.getTimestamp(17).getTime();
        long cooldown = row.getLong(15), recovery = row.getLong(16);
        var phase = LlmHealthStore.Phase.from(now, cooldown, recovery);
        long unhealthy = 0;
        LlmHealthStore.BackgroundStatus background = null;
        if (policy.background() != null) {
            unhealthy = row.getLong(28);
            if (phase != LlmHealthStore.Phase.COOLDOWN && unhealthy > now) phase = LlmHealthStore.Phase.UNHEALTHY;
            long checked = row.getLong(29);
            if (!row.wasNull()) {
                int status = row.getInt(30);
                background = new LlmHealthStore.BackgroundStatus(row.wasNull() ? null : status, checked);
            }
        }
        long remaining = direct
                ? LlmHealthStore.Candidate.retryAfter(
                        now, cooldown, recovery, unhealthy, row.getLong(33), row.getLong(34))
                : 0;
        return new LlmHealthStore.Candidate(target, phase, background, remaining);
    }

    @Override
    public <T> T dispatchCurrent(Route selected, UpstreamTargetPolicy policy, Dispatch<T> dispatch) throws Exception {
        URI endpoint = policy.validate(selected.baseUrl());
        return dispatchVerified(null, selected, endpoint, null, null, dispatch);
    }

    @Override
    public <T> T dispatchGranted(
            String tokenId, Route selected, UpstreamTargetPolicy targets, Recheck caller, Dispatch<T> dispatch)
            throws Exception {
        return dispatchGranted(tokenId, selected, null, targets, caller, dispatch);
    }

    @Override
    public <T> T dispatchGranted(
            String tokenId,
            Route selected,
            LlmProviderAccountStore.Selection account,
            UpstreamTargetPolicy targets,
            Recheck caller,
            Dispatch<T> dispatch)
            throws Exception {
        return dispatchGranted(tokenId, selected, account, null, targets, caller, dispatch);
    }

    @Override
    public <T> T dispatchGranted(
            String tokenId,
            Route selected,
            LlmProviderAccountStore.Selection account,
            String localTokenOwner,
            UpstreamTargetPolicy targets,
            Recheck caller,
            Dispatch<T> dispatch)
            throws Exception {
        Objects.requireNonNull(tokenId);
        URI endpoint = targets.validate(selected.baseUrl());
        caller.run();
        return dispatchVerified(tokenId, selected, endpoint, account, localTokenOwner, dispatch);
    }

    private <T> T dispatchVerified(
            String tokenId,
            Route selected,
            URI endpoint,
            LlmProviderAccountStore.Selection account,
            String localTokenOwner,
            Dispatch<T> dispatch)
            throws Exception {
        // Verify the exact grant, registration and selected credential from one statement after DNS and caller checks.
        // Release the JDBC connection before transport I/O.
        Model model;
        String adapter;
        String secret;
        boolean member =
                localTokenOwner != null && !"bootstrap".equals(localTokenOwner) && !PLATFORM.equals(selected.teamId());
        try (Connection c = db.getConnection();
                var ps = verification(c, selected, tokenId != null, account != null, member)) {
            int index = 1;
            if (member) ps.setString(index++, localTokenOwner);
            ps.setString(index++, selected.teamId());
            ps.setString(index++, selected.registrationAlias());
            ps.setString(index++, selected.modelId());
            ps.setLong(index++, selected.modelVersion());
            ps.setString(index++, selected.providerId());
            ps.setLong(index++, selected.providerVersion());
            if (tokenId != null) {
                bindGrant(ps, index, tokenId);
                index += 2;
            }
            if (selected.wildcard()) ps.setString(index, selected.alias());
            try (var rows = ps.executeQuery()) {
                if (!rows.next() || !selected.registrationAlias().equals(rows.getString(3))) throw new Conflict();
                if (!selected.baseUrl().equals(rows.getString(11))) throw new Conflict();
                adapter = rows.getString(9);
                boolean platformAccount =
                        PLATFORM.equals(rows.getString(14)) && LlmProviderAccountStore.supports(adapter);
                String accountId = platformAccount ? selected.providerId() : null;
                var accountTags =
                        platformAccount ? LlmResourceTags.fromStorage(rows.getString(15)) : Map.<String, String>of();
                if (account == null) {
                    secret = cipher.decrypt(rows.getString(10));
                } else {
                    var credential = JdbcLlmProviderAccountStore.readCredential(
                            rows, VERIFIED_ACCOUNT_FIRST_COLUMN, selected, account, cipher);
                    secret = credential.secret();
                    accountId = account.id();
                    accountTags = credential.tags();
                }
                String memberId = rows.getString(16);
                if (member && !localTokenOwner.equals(memberId)) memberId = null;
                String deployment = rows.getString(5);
                if (selected.wildcard()) {
                    String capture = LlmWildcardAlias.capture(selected.registrationAlias(), selected.alias());
                    if (capture == null) throw new Conflict();
                    deployment = LlmWildcardAlias.upstream(deployment, capture);
                    if (deployment == null || deployment.isBlank()) throw new Conflict();
                }
                model = readModel(
                        rows,
                        selected.alias(),
                        deployment,
                        null,
                        rows.getString(12),
                        LlmResourceTags.fromStorage(rows.getString(13)),
                        accountId,
                        accountTags,
                        memberId,
                        LlmModelNetworks.fromStorage(rows.getString(17), rows.getString(18), rows.getString(19)),
                        LlmPassthroughMatch.fromStorage(rows.getString("verified_passthrough_match")),
                        providerParameters(rows.getString(20), adapter));
                if (selected.providerModel() != null
                        && !selected.providerModel().equals(model.providerModel())) throw new Conflict();
                if (!selected.teamId().equals(model.teamId())) throw new Conflict();
                if (!selected.adapter().equals(adapter)
                        || !LlmRegistry.supportsModel(adapter, model.capability(), model.providerModel()))
                    throw new Conflict();
                if (secret == null) throw new Conflict();
            }
        }
        return dispatch.send(model, adapter, endpoint, secret);
    }

    Map<String, JdbcLlmProviderAccountStore.AccountState> captureAccountBatch(
            Connection c, Map<String, Route> providers) throws SQLException {
        return JdbcLlmProviderAccountStore.captureBatch(c, providers, cipher);
    }

    JdbcLlmProviderAccountStore.AccountState captureAccounts(Connection c, Route route) throws SQLException {
        return JdbcLlmProviderAccountStore.capture(c, route, cipher);
    }

    /** Capture model and primary credential in the same transaction as the route generation. */
    CapturedRoute captureRoute(Connection c, Route selected) throws SQLException {
        try (var ps = c.prepareStatement(verificationQuery(c, selected.priority() == 0, false, false, false))) {
            ps.setString(1, selected.teamId());
            ps.setString(2, selected.registrationAlias());
            ps.setString(3, selected.modelId());
            ps.setLong(4, selected.modelVersion());
            ps.setString(5, selected.providerId());
            ps.setLong(6, selected.providerVersion());
            try (var rows = ps.executeQuery()) {
                if (!rows.next()
                        || !selected.registrationAlias().equals(rows.getString(3))
                        || !selected.baseUrl().equals(rows.getString(11))) throw new Conflict();
                String adapter = rows.getString(9);
                String secret = cipher.decrypt(rows.getString(10));
                if (secret == null || !selected.adapter().equals(adapter)) throw new Conflict();
                boolean platformAccount =
                        PLATFORM.equals(rows.getString(14)) && LlmProviderAccountStore.supports(adapter);
                String accountId = platformAccount ? selected.providerId() : null;
                var accountTags =
                        platformAccount ? LlmResourceTags.fromStorage(rows.getString(15)) : Map.<String, String>of();
                Model model = readModel(
                        rows,
                        selected.alias(),
                        rows.getString(5),
                        null,
                        rows.getString(12),
                        LlmResourceTags.fromStorage(rows.getString(13)),
                        accountId,
                        accountTags,
                        null,
                        LlmModelNetworks.fromStorage(rows.getString(17), rows.getString(18), rows.getString(19)),
                        LlmPassthroughMatch.fromStorage(rows.getString("verified_passthrough_match")),
                        providerParameters(rows.getString(20), adapter));
                if (!selected.teamId().equals(model.teamId())
                        || !Objects.equals(selected.providerModel(), model.providerModel())) throw new Conflict();
                return new CapturedRoute(model, adapter, secret);
            }
        }
    }

    static final class CapturedRoute {
        private final Model model;
        private final String adapter;
        private final String secret;

        CapturedRoute(Model model, String adapter, String secret) {
            this.model = model;
            this.adapter = adapter;
            this.secret = secret;
        }

        Model model() {
            return model;
        }

        String adapter() {
            return adapter;
        }

        String secret() {
            return secret;
        }

        boolean sameData(CapturedRoute other) {
            return other != null
                    && model.equals(other.model)
                    && adapter.equals(other.adapter)
                    && secret.equals(other.secret);
        }
    }

    private static PreparedStatement verification(
            Connection c, Route selected, boolean granted, boolean account, boolean member) throws SQLException {
        String sql = verificationQuery(c, selected.priority() == 0, granted, account, member);
        if (selected.wildcard()) {
            if (selected.priority() != 0
                    || selected.capability() == Capability.PASSTHROUGH
                    || selected.providerModel() == null
                    || !LlmWildcardAlias.concrete(selected.alias())) throw new Conflict();
            // Resolve shadowing before eligibility or grants, in the same statement that returns the credential.
            // Concrete aliases are ASCII. A binary operand keeps MySQL's default collation from folding case.
            String type = "MySQL".equals(c.getMetaData().getDatabaseProductName()) ? "BINARY" : "VARCHAR(128)";
            sql +=
                    """
                     AND m.id=(SELECT id FROM clever_llm_model
                       CROSS JOIN (SELECT CAST(? AS %s) AS requested_alias) request_name
                       WHERE team_id=m.team_id AND (name=requested_alias OR (%s))
                       ORDER BY CASE WHEN POSITION('*' IN name)=0 THEN 0 ELSE 1 END,CHAR_LENGTH(name) DESC,name
                       LIMIT 1)
                    """
                            .formatted(type, WILDCARD_MATCH.formatted("requested_alias"));
        }
        return c.prepareStatement(sql);
    }

    private static String verificationQuery(
            Connection c, boolean primary, boolean granted, boolean account, boolean member) throws SQLException {
        return VERIFY_COLUMNS
                + (primary ? "COALESCE(s.provider_model,m.provider_model)" : "f.provider_model")
                + VERIFY_META
                + (member ? VERIFIED_MEMBER : ",NULL")
                + MODEL_NETWORKS
                + (primary ? PRIMARY_TARGET_NETWORKS : BACKUP_TARGET_NETWORKS)
                + ",p.request_parameters"
                + (account ? "," + JdbcLlmProviderAccountStore.snapshotColumns(c) : "")
                + "," + PASSTHROUGH_MATCH + " AS verified_passthrough_match"
                + (primary ? PRIMARY : BACKUP)
                + (account ? JdbcLlmProviderAccountStore.SNAPSHOT_JOINS : "")
                + BY_ALIAS
                + VERSIONS
                + (granted ? GRANTED : "");
    }

    private static void bindGrant(PreparedStatement ps, int index, String tokenId) throws SQLException {
        ps.setString(index, tokenId);
        ps.setLong(index + 1, Instant.now().getEpochSecond());
    }

    @Override
    public List<Alias> discover(String tokenId, String team) throws SQLException {
        return query(
                "SELECT m.id,m.name" + MODEL_NETWORKS + PRIMARY + ELIGIBLE + CONCRETE_ALIAS + GRANTED
                        + " UNION SELECT m.id,m.name" + MODEL_NETWORKS + BACKUP + ELIGIBLE + CONCRETE_ALIAS + GRANTED
                        + " ORDER BY 2",
                row -> new Alias(
                        row.getString(1),
                        row.getString(2),
                        LlmModelNetworks.fromStorage(row.getString(3), row.getString(4))),
                team,
                tokenId,
                Instant.now().getEpochSecond(),
                team,
                tokenId,
                Instant.now().getEpochSecond());
    }

    @Override
    public Settings settings(String tokenId) throws SQLException {
        try (var c = db.getConnection();
                var ps = prepare(
                        c,
                        """
                        SELECT t.llm_version,t.suspended,t.revoked_at,g.model_id
                        FROM clever_api_token t LEFT JOIN clever_llm_token_model g ON g.token_id=t.jti
                        WHERE t.jti=? ORDER BY g.model_id
                        """,
                        tokenId);
                var rows = ps.executeQuery()) {
            if (!rows.next()) throw new java.util.NoSuchElementException();
            long version = rows.getLong(1);
            boolean suspended = rows.getBoolean(2);
            long revoked = rows.getLong(3);
            Long revokedAt = rows.wasNull() ? null : revoked;
            List<String> ids = new ArrayList<>();
            do {
                String id = rows.getString(4);
                if (id != null) ids.add(id);
            } while (rows.next());
            return new Settings(version, suspended, revokedAt, List.copyOf(ids));
        }
    }

    @Override
    public void issue(ApiTokenRecord record, Set<String> modelIds) throws Exception {
        String team = grantScope(record);
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                JdbcApiTokenStore.insert(c, record);
                insertGrants(c, record.jti(), team, modelIds);
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Override
    public void update(ApiTokenRecord record, long version, Set<String> modelIds, Boolean suspended)
            throws SQLException {
        String team = grantScope(record);
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var ps = prepare(
                        c,
                        """
                        UPDATE clever_api_token SET llm_version=llm_version+1,suspended=COALESCE(?,suspended)
                        WHERE jti=? AND subject=? AND llm_version=? AND revoked_at IS NULL AND expires_at>?
                        """,
                        suspended,
                        record.jti(),
                        record.subject(),
                        version,
                        Instant.now().getEpochSecond())) {
                    if (ps.executeUpdate() != 1) throw new Conflict();
                }
                if (modelIds != null) {
                    try (var ps = prepare(c, "DELETE FROM clever_llm_token_model WHERE token_id=?", record.jti())) {
                        ps.executeUpdate();
                    }
                    insertGrants(c, record.jti(), team, modelIds);
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && constraintViolation(sql)) throw new Conflict();
                throw e;
            }
        }
    }

    private static String grantScope(ApiTokenRecord record) {
        if (record.teams() == null
                || record.teams().size() > 1
                || record.teams().contains(PLATFORM)
                || !(record.permissions().contains("llm.invoke")
                        || record.permissions().contains("*")))
            throw new IllegalArgumentException("Model grants require llm.invoke and at most one team");
        return record.teams().isEmpty() ? PLATFORM : record.teams().iterator().next();
    }

    private static void insertGrants(Connection c, String tokenId, String team, Set<String> modelIds)
            throws SQLException {
        if (modelIds.size() > MAX_GRANTS) throw new IllegalArgumentException("Too many model grants");
        try (var ps = c.prepareStatement(
                """
                INSERT INTO clever_llm_token_model(token_id,team_id,model_id)
                SELECT ?,m.team_id,m.id FROM clever_llm_model m
                JOIN clever_llm_scope owner_scope ON owner_scope.id=m.team_id WHERE m.team_id=? AND m.id=?
                """)) {
            ps.setString(1, tokenId);
            ps.setString(2, team);
            for (String id : modelIds) {
                ps.setString(3, id);
                if (ps.executeUpdate() != 1) throw new IllegalArgumentException("Invalid model grant for scope");
            }
        }
    }

    @Override
    public Fallbacks fallbacks(String team, String modelId) throws SQLException {
        try (var c = db.getConnection();
                var s = prepare(
                        c,
                        """
                SELECT COALESCE(s.version,m.version),f.provider_id,f.provider_model,f.target_weight,
                       COALESCE(s.routing_strategy,m.routing_strategy),COALESCE(s.primary_weight,m.primary_weight),
                       CASE WHEN s.id IS NULL THEN m.retry_policy ELSE s.retry_policy END,
                       CASE WHEN s.id IS NULL THEN m.health_policy ELSE s.health_policy END,
                       COALESCE(s.primary_priority_tier,m.primary_priority_tier), f.priority_tier,
                       CASE WHEN s.id IS NULL THEN m.routing_tags ELSE s.routing_tags END,
                       CASE WHEN s.id IS NULL THEN m.attempt_timeouts ELSE s.attempt_timeouts END,
                       CASE WHEN s.id IS NULL THEN m.primary_allowed_cidrs ELSE s.primary_allowed_cidrs END,
                       f.allowed_cidrs,
                       CASE WHEN s.id IS NULL THEN m.responses_surfaces ELSE s.responses_surfaces END,
                       CASE WHEN s.id IS NULL THEN m.effort_mappings ELSE s.effort_mappings END,
                       CASE WHEN s.id IS NULL THEN m.instruction_policies ELSE s.instruction_policies END,
                       CASE WHEN s.id IS NULL THEN m.routing_options ELSE s.routing_options END
                FROM clever_llm_model m
                  LEFT JOIN clever_llm_model s ON s.id=m.catalog_model_id
                  LEFT JOIN clever_llm_fallback f ON COALESCE(s.team_id,m.team_id)=f.team_id
                  AND COALESCE(s.id,m.id)=f.model_id WHERE m.team_id=? AND m.id=? ORDER BY f.priority
                """,
                        team,
                        modelId);
                var r = s.executeQuery()) {
            if (!r.next()) throw new java.util.NoSuchElementException();
            long version = r.getLong(1);
            var strategy = RoutingStrategy.fromWireName(r.getString(5));
            int primaryWeight = r.getInt(6);
            var retry = retryPolicy(r.getString(7));
            var storedOptions = r.getString(18);
            var health = healthPolicy(r.getString(8), storedOptions);
            int primaryPriorityTier = r.getInt(9);
            var routingTags = routingTags(r.getString(11));
            var timeouts = attemptTimeouts(r.getString(12));
            var primaryNetworks = LlmModelNetworks.fromStorage(r.getString(13), null);
            var surfaces = responsesSurfaces(r.getString(15));
            var efforts = effortMappings(r.getString(16));
            var instructions = instructionPolicies(r.getString(17));
            var options = routingOptions(storedOptions);
            var targets = new java.util.ArrayList<Target>(MAX_FALLBACKS);
            do {
                if (r.getString(2) != null)
                    targets.add(new Target(
                            r.getString(2),
                            r.getString(3),
                            r.getInt(4),
                            r.getInt(10),
                            LlmModelNetworks.fromStorage(r.getString(14), null)));
            } while (r.next());
            return new Fallbacks(
                    version,
                    targets,
                    strategy,
                    primaryWeight,
                    retry,
                    health,
                    primaryPriorityTier,
                    routingTags,
                    timeouts,
                    surfaces,
                    primaryNetworks,
                    efforts,
                    instructions,
                    options);
        }
    }

    private static LlmRoutingOptions routingOptions(String value) throws SQLException {
        try {
            return LlmRoutingOptions.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM routing options", failure);
        }
    }

    private static LlmRoutingTags routingTags(String value) throws SQLException {
        try {
            return LlmRoutingTags.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM routing tags", failure);
        }
    }

    private static LlmInstructionPolicy.Policy instructionPolicies(String value) throws SQLException {
        try {
            return LlmInstructionPolicy.Policy.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM instruction policies", failure);
        }
    }

    private static LlmEffortMapping.Policy effortMappings(String value) throws SQLException {
        try {
            return LlmEffortMapping.Policy.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM effort mappings", failure);
        }
    }

    private static LlmResponsesSurface.Policy responsesSurfaces(String value) throws SQLException {
        try {
            return LlmResponsesSurface.Policy.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM Responses surfaces", failure);
        }
    }

    private static LlmTargetTimeouts.Policy attemptTimeouts(String value) throws SQLException {
        try {
            return LlmTargetTimeouts.Policy.fromStorage(value);
        } catch (RuntimeException failure) {
            throw new SQLException("Invalid persisted LLM target timeouts", failure);
        }
    }

    private static LlmRetryPolicy retryPolicy(String value) throws SQLException {
        try {
            return LlmRetryPolicy.fromStorage(value);
        } catch (RuntimeException e) {
            throw new SQLException("Invalid persisted LLM retry policy", e);
        }
    }

    private static LlmHealthPolicy healthPolicy(String value, String routingOptions) throws SQLException {
        try {
            return LlmHealthPolicy.fromStorage(value, routingOptions);
        } catch (RuntimeException e) {
            throw new SQLException("Invalid persisted LLM health policy", e);
        }
    }

    @Override
    public void replaceFallbacks(String team, String modelId, Fallbacks policy) throws SQLException {
        var targets = policy.targets();
        if (targets.size() > MAX_FALLBACKS) throw new IllegalArgumentException("Too many fallback targets");
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var s = prepare(
                                c,
                                "SELECT provider_id,name FROM clever_llm_model WHERE team_id=? AND id=? AND version=?"
                                        + " AND catalog_model_id IS NULL FOR UPDATE",
                                team,
                                modelId,
                                policy.version());
                        var r = s.executeQuery()) {
                    if (!r.next()) throw new Conflict();
                    if (!targets.isEmpty() && LlmWildcardAlias.wildcard(r.getString(2))) throw new Conflict();
                    String primary = r.getString(1);
                    if (targets.stream().anyMatch(t -> primary.equals(t.providerId()))) throw new Conflict();
                }
                try (var s =
                        prepare(c, "DELETE FROM clever_llm_fallback WHERE team_id=? AND model_id=?", team, modelId)) {
                    s.executeUpdate();
                }
                int priority = 0;
                for (var t : targets) {
                    try (var s = prepare(
                            c,
                            """
                            INSERT INTO clever_llm_fallback
                              (team_id,model_id,priority,provider_id,provider_model,target_weight,priority_tier,allowed_cidrs)
                            VALUES(?,?,?,?,?,?,?,?)
                            """,
                            team,
                            modelId,
                            ++priority,
                            t.providerId(),
                            t.providerModel(),
                            t.weight(),
                            t.priorityTier(),
                            t.networks().storageValue())) {
                        s.executeUpdate();
                    }
                }
                try (var s = prepare(
                        c,
                        """
                        UPDATE clever_llm_model
                        SET version=version+1,routing_strategy=?,primary_weight=?,retry_policy=?,health_policy=?,
                            primary_priority_tier=?,routing_tags=?,attempt_timeouts=?,responses_surfaces=?,primary_allowed_cidrs=?,effort_mappings=?,instruction_policies=?,routing_options=?
                        WHERE team_id=? AND id=?
                        """,
                        policy.strategy().wireName(),
                        policy.primaryWeight(),
                        LlmRetryPolicy.DEFAULT.equals(policy.retryPolicy())
                                ? null
                                : policy.retryPolicy().toJson().toString(),
                        policy.healthPolicy() == null
                                ? null
                                : policy.healthPolicy().toStorage(),
                        policy.primaryPriorityTier(),
                        policy.routingTags().toStorage(),
                        policy.timeouts().toStorage(),
                        policy.responsesSurfaces().toStorage(),
                        policy.primaryNetworks().storageValue(),
                        policy.effortMappings().toStorage(),
                        policy.instructionPolicies().toStorage(),
                        policy.routingOptions().toStorage(policy.healthPolicy()),
                        team,
                        modelId)) {
                    s.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && constraintViolation(sql)) throw new Conflict();
                throw e;
            }
        }
    }

    private void write(String sql, Object... args) throws SQLException {
        try (Connection c = db.getConnection();
                var ps = prepare(c, sql, args)) {
            if (ps.executeUpdate() != 1) throw new Conflict();
        } catch (SQLException e) {
            if (constraintViolation(e)) throw new Conflict();
            throw e;
        }
    }

    private static boolean constraintViolation(SQLException e) {
        return e.getSQLState() != null && e.getSQLState().startsWith("23");
    }

    @FunctionalInterface
    private interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    private <T> List<T> query(String sql, Row<T> mapper, Object... args) throws SQLException {
        try (Connection c = db.getConnection()) {
            return query(c, sql, mapper, args);
        }
    }

    private static <T> List<T> query(Connection c, String sql, Row<T> mapper, Object... args) throws SQLException {
        try (var ps = prepare(c, sql, args);
                var rows = ps.executeQuery()) {
            List<T> result = new ArrayList<>();
            while (rows.next()) result.add(mapper.read(rows));
            return result;
        }
    }

    static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
    }
}
