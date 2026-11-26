package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.DirectProxyMrtrBinding;
import icu.funkye.clever.mcp.DirectProxyMrtrCoordinator;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Encrypted, identity-bound, one-use MRTR continuation lifecycle across independent JDBC instances. */
class JdbcDirectProxyMrtrStoreTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String ARG_FINGERPRINT = "A:" + "a".repeat(64);

    @Test
    void encryptedContinuationCanBeConsumedOnceAcrossJdBcReplicasWithExactScope() throws Exception {
        Fixture fixture = fixture();
        JdbcDirectProxyMrtrStore writer = fixture.writer();
        JdbcDirectProxyMrtrStore reader = fixture.reader();
        Principal creator = principal("user-1", "agent-a", CredentialType.SESSION);
        long now = System.currentTimeMillis();
        String opaqueId = UUID.randomUUID().toString();
        String upstreamState = "opaque\u0000secret\nrequest-state";
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("confirmation")
                .put("method", "elicitation/create")
                .putObject("params")
                .put("message", "Confirm action");
        DirectProxyMrtrBinding binding = new DirectProxyMrtrBinding(
                opaqueId,
                "gateway-1",
                7L,
                "risky-tool",
                ARG_FINGERPRINT,
                creator.subject(),
                creator.credentialType(),
                "agent-a",
                upstreamState,
                requests,
                now,
                now + 60_000L);
        writer.create(binding);

        // A record may appear in an exception, trace or an accidentally
        // added log statement. Neither bearer handle nor any secret/identity
        // is permitted in its generated diagnostic representation.
        assertThat(binding.toString())
                .doesNotContain(
                        opaqueId, upstreamState, "secret", "user-1", "agent-a", "Confirm action", "confirmation");

        String[] row = ciphertext(fixture.ds(), opaqueId);
        assertThat(row[0]).startsWith(fixture.cipher().currentEnvelopePrefix()).doesNotContain(upstreamState, "secret");
        assertThat(row[1])
                .startsWith(fixture.cipher().currentEnvelopePrefix())
                .doesNotContain("Confirm action", "confirmation");

        assertThat(reader.consumeOnce(
                        opaqueId,
                        principal("other-user", "agent-a", CredentialType.SESSION),
                        "gateway-1",
                        7L,
                        "risky-tool",
                        ARG_FINGERPRINT,
                        now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(
                        opaqueId,
                        principal("user-1", "other-agent", CredentialType.SESSION),
                        "gateway-1",
                        7L,
                        "risky-tool",
                        ARG_FINGERPRINT,
                        now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(
                        opaqueId,
                        principal("user-1", "agent-a", CredentialType.API_TOKEN),
                        "gateway-1",
                        7L,
                        "risky-tool",
                        ARG_FINGERPRINT,
                        now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(opaqueId, creator, "other-gateway", 7L, "risky-tool", ARG_FINGERPRINT, now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(opaqueId, creator, "gateway-1", 8L, "risky-tool", ARG_FINGERPRINT, now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(opaqueId, creator, "gateway-1", 7L, "another-tool", ARG_FINGERPRINT, now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce(opaqueId, creator, "gateway-1", 7L, "risky-tool", "A:" + "b".repeat(64), now + 1))
                .isEmpty();
        assertThat(reader.consumeOnce("missing-id", creator, "gateway-1", 7L, "risky-tool", ARG_FINGERPRINT, now + 1))
                .isEmpty();

        DirectProxyMrtrBinding consumed = reader.consumeOnce(
                        opaqueId, creator, "gateway-1", 7L, "risky-tool", ARG_FINGERPRINT, now + 2)
                .orElseThrow();
        assertThat(consumed.id()).isEqualTo(opaqueId);
        assertThat(consumed.upstreamRequestState()).isEqualTo(upstreamState);
        assertThat(consumed.inputRequests()).isEqualTo(requests);
        assertThat(consumed.creatorWorkloadId()).isEqualTo("agent-a");
        assertThat(consumed.argumentsFingerprint()).isEqualTo(ARG_FINGERPRINT);
        assertThat(writer.consumeOnce(opaqueId, creator, "gateway-1", 7L, "risky-tool", ARG_FINGERPRINT, now + 3))
                .isEmpty();

        // Callers cannot mutate the returned input request snapshot in place.
        ((ObjectNode) consumed.inputRequests()).withObject("confirmation").put("method", "roots/list");
        assertThat(consumed.inputRequests()).isEqualTo(requests);
    }

    @Test
    void coordinatorHidesPrivateUpstreamStateAndAuthorizesExactRetryAcrossReplicas() throws Exception {
        Fixture fixture = fixture();
        Principal identity = principal("user-1", null, CredentialType.SESSION);
        long now = System.currentTimeMillis();
        DirectProxyMrtrCoordinator initial = new DirectProxyMrtrCoordinator(fixture.writer(), Duration.ofSeconds(60));
        DirectProxyMrtrCoordinator resume = new DirectProxyMrtrCoordinator(fixture.reader(), Duration.ofSeconds(60));

        ObjectNode invocation = JSON.createObjectNode().put("name", "approval-tool");
        invocation.putObject("arguments").put("value", 7);
        invocation
                .putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("roots");
        ObjectNode upstream = JSON.createObjectNode()
                .put("resultType", "input_required")
                .put("requestState", "private-upstream-continuation-token");
        ObjectNode issued = upstream.putObject("inputRequests");
        issued.putObject("roots-1").put("method", "roots/list");

        ObjectNode shownToClient =
                initial.bindInputRequired(upstream, invocation, identity, "gateway-1", 7L, "approval-tool", now);
        String local = shownToClient.path("requestState").asText();
        assertThat(local).isNotEqualTo("private-upstream-continuation-token");
        assertThat(UUID.fromString(local).version()).isEqualTo(4);
        assertThat(shownToClient.toString()).doesNotContain("private-upstream-continuation-token");
        assertThat(shownToClient.path("inputRequests")).isEqualTo(issued);

        ObjectNode submitted = invocation.deepCopy();
        submitted.put("requestState", local);
        submitted
                .putObject("inputResponses")
                .putObject("roots-1")
                .putArray("roots")
                .addObject()
                .put("uri", "file:///tmp/work");

        ObjectNode alteredArguments = submitted.deepCopy();
        alteredArguments.withObject("arguments").put("value", 8);
        assertThatThrownBy(() ->
                        resume.prepareRetry(alteredArguments, identity, "gateway-1", 7L, "approval-tool", now + 1))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        assertThatThrownBy(() -> resume.prepareRetry(
                        submitted,
                        principal("other-user", null, CredentialType.SESSION),
                        "gateway-1",
                        7L,
                        "approval-tool",
                        now + 1))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        assertThatThrownBy(() -> resume.prepareRetry(submitted, identity, "gateway-1", 8L, "approval-tool", now + 1))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));

        ObjectNode trustedUpstreamParams =
                resume.prepareRetry(submitted, identity, "gateway-1", 7L, "approval-tool", now + 2);
        assertThat(trustedUpstreamParams.path("requestState").asText())
                .isEqualTo("private-upstream-continuation-token");
        assertThat(trustedUpstreamParams
                        .path("inputResponses")
                        .path("roots-1")
                        .path("roots")
                        .get(0)
                        .path("uri")
                        .asText())
                .isEqualTo("file:///tmp/work");
        assertThat(submitted.path("requestState").asText()).isEqualTo(local);
        assertThatThrownBy(() -> resume.prepareRetry(submitted, identity, "gateway-1", 7L, "approval-tool", now + 3))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }

    @Test
    void simultaneousCrossReplicaClaimsConsumeTheOpaqueContinuationOnlyOnce() throws Exception {
        Fixture fixture = fixture();
        Principal identity = principal("user-1", null, CredentialType.SESSION);
        long now = System.currentTimeMillis();
        DirectProxyMrtrBinding binding = new DirectProxyMrtrBinding(
                UUID.randomUUID().toString(),
                "gateway-1",
                3,
                "tool",
                ARG_FINGERPRINT,
                identity.subject(),
                identity.credentialType(),
                null,
                "upstream-secret",
                null,
                now,
                now + 60_000L);
        fixture.writer().create(binding);

        CountDownLatch bothReady = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<Boolean> claimA = () -> {
            bothReady.countDown();
            if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("replica B not ready");
            return fixture.writer()
                    .consumeOnce(binding.id(), identity, "gateway-1", 3, "tool", ARG_FINGERPRINT, now + 1)
                    .isPresent();
        };
        Callable<Boolean> claimB = () -> {
            bothReady.countDown();
            if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("replica A not ready");
            return fixture.reader()
                    .consumeOnce(binding.id(), identity, "gateway-1", 3, "tool", ARG_FINGERPRINT, now + 1)
                    .isPresent();
        };
        boolean first;
        boolean second;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> a = pool.submit(claimA);
            Future<Boolean> b = pool.submit(claimB);
            assertThat(bothReady.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            first = a.get(10, TimeUnit.SECONDS);
            second = b.get(10, TimeUnit.SECONDS);
        }
        assertThat(List.of(first, second)).containsExactlyInAnyOrder(true, false);
        assertThat(fixture.reader()
                        .consumeOnce(binding.id(), identity, "gateway-1", 3, "tool", ARG_FINGERPRINT, now + 2))
                .isEmpty();
    }

    @Test
    void predictableClientStateHandleIsRejectedBeforePersistence() throws Exception {
        assertThatThrownBy(() -> new DirectProxyMrtrBinding(
                        "user-supplied-token",
                        "gateway-1",
                        1,
                        "tool",
                        ARG_FINGERPRINT,
                        "user-1",
                        CredentialType.SESSION,
                        null,
                        "private-upstream-state",
                        null,
                        1,
                        2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UUIDv4");
    }

    @Test
    void expiryAndSizeBudgetsFailClosedWithoutLeakingUpstreamState() throws Exception {
        Fixture fixture = fixture();
        Principal user = principal("user-2", null, CredentialType.SESSION);
        long now = System.currentTimeMillis();
        DirectProxyMrtrBinding expired = new DirectProxyMrtrBinding(
                UUID.randomUUID().toString(),
                "gateway-2",
                1,
                "tool",
                ARG_FINGERPRINT,
                user.subject(),
                user.credentialType(),
                null,
                "secret-state",
                null,
                now - 5_000,
                now - 1_000);
        fixture.writer().create(expired);
        assertThat(fixture.reader().consumeOnce(expired.id(), user, "gateway-2", 1, "tool", ARG_FINGERPRINT, now))
                .isEmpty();
        assertThat(fixture.reader().deleteExpired(now, 1)).isEqualTo(1);
        assertThat(fixture.writer().deleteExpired(now, 1)).isZero();
        assertThat(rowCount(fixture.ds(), expired.id())).isZero();

        DirectProxyMrtrBinding oversizedState = new DirectProxyMrtrBinding(
                UUID.randomUUID().toString(),
                "gateway-2",
                1,
                "tool",
                ARG_FINGERPRINT,
                user.subject(),
                user.credentialType(),
                null,
                "x".repeat(JdbcDirectProxyMrtrStore.MAX_UPSTREAM_STATE_BYTES + 1),
                null,
                now,
                now + 5_000);
        assertThatThrownBy(() -> fixture.writer().create(oversizedState))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("size budget");
        assertThat(rowCount(fixture.ds(), oversizedState.id())).isZero();

        ObjectNode hugeInput = JSON.createObjectNode();
        hugeInput.putObject("request").put("raw", "x".repeat(JdbcDirectProxyMrtrStore.MAX_INPUT_REQUESTS_BYTES + 1));
        DirectProxyMrtrBinding oversizedRequests = new DirectProxyMrtrBinding(
                UUID.randomUUID().toString(),
                "gateway-2",
                1,
                "tool",
                ARG_FINGERPRINT,
                user.subject(),
                user.credentialType(),
                null,
                "short-upstream-state",
                hugeInput,
                now,
                now + 5_000);
        assertThatThrownBy(() -> fixture.writer().create(oversizedRequests))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("input requests exceed size budget");
        assertThat(rowCount(fixture.ds(), oversizedRequests.id())).isZero();

        assertThatThrownBy(() -> fixture.reader().deleteExpired(now, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.reader().deleteExpired(now, 10_001))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Principal principal(String subject, String workloadId, CredentialType credential) {
        WorkloadIdentity workload =
                workloadId == null ? null : new WorkloadIdentity(workloadId, WorkloadKind.AGENT, workloadId, null);
        return new Principal(subject, credential, Set.of("tools.execute"), Map.of(), null, false, null, workload);
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mrtr_binding_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        byte[] raw = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        String key = Base64.getEncoder().encodeToString(raw);
        SecretCipher cipherA = SecretCipher.fromBase64(Optional.of(key));
        SecretCipher cipherB = SecretCipher.fromBase64(Optional.of(key));
        return new Fixture(
                ds, cipherA, new JdbcDirectProxyMrtrStore(ds, cipherA), new JdbcDirectProxyMrtrStore(ds, cipherB));
    }

    private static String[] ciphertext(JdbcDataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT upstream_state_enc,input_requests_enc "
                        + "FROM clever_direct_mrtr_binding WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return new String[] {rs.getString(1), rs.getString(2)};
            }
        }
    }

    private static long rowCount(JdbcDataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT COUNT(*) FROM clever_direct_mrtr_binding WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private record Fixture(
            JdbcDataSource ds, SecretCipher cipher, JdbcDirectProxyMrtrStore writer, JdbcDirectProxyMrtrStore reader) {}
}
