import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real-HTTP driver for issue #436: two independent gateway JVMs against one database, plus a
 * synthetic upstream that can be frozen to observe in-flight behaviour. Only issues HTTP to the
 * already-running gateways/upstream and reads the shared database directly for reconciliation.
 *
 * <p>The driver is the authority on success: each phase asserts its own invariants (all expected
 * 200s, upstream hits == requests == settled ledger rows, logins/role-changes performed, zero
 * failures) and throws a named exception on any violation. {@link #main} turns that into a
 * non-zero exit; the shell only propagates the exit status.
 *
 * <p>Secrets never appear in argv or output: the DB connection comes from env DBTEST_URL /
 * DBTEST_USER / DBTEST_PASS and the admin password from env ADMIN_PW. Bearer tokens live only in
 * the scenario work directory (an in-memory tmpfs in the pod), never printed or passed on the
 * command line. Error messages report only HTTP status codes / identifiers, never response bodies
 * that could carry a token.
 *
 * <pre>
 *   wait      &lt;base&gt; &lt;timeoutSecs&gt;
 *   dbwait    &lt;timeoutSecs&gt;
 *   dbinit
 *   setup            &lt;gw1&gt; &lt;upstreamBase&gt; &lt;budget&gt;
 *   inflight-login   &lt;gw1&gt; &lt;gw2&gt; &lt;ctlBase&gt;
 *   revoke           &lt;gw1&gt; &lt;gw2&gt; &lt;ctlBase&gt;
 *   traffic          &lt;gw1&gt; &lt;gw2&gt; &lt;ctlBase&gt; &lt;concurrency&gt; &lt;without|with|unrelated&gt;
 * </pre>
 */
public final class Http436 {
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OUTCOME = Pattern.compile("\"outcome\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern ACCESS = Pattern.compile("\"access_token\"\\s*:\\s*\"([^\"]+)\"");
    private static final String TBODY =
            "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    static final String ADMIN_USER = "smoke";
    // Fixed pricing from setup: 125000 per million tokens, hold=1. A synthetic completion has
    // prompt_tokens=5 (none cached) and completion_tokens=3, so the settled estimate is
    // (125000*5 + 125000*3) / 1e6 = 1.000000 exactly. Every success settles this same amount.
    private static final BigDecimal FIXED_PRICE = new BigDecimal("1.000000");

    public static void main(String[] args) {
        try {
            dispatch(args);
        } catch (Throwable t) {
            String msg = t.getMessage();
            // Named, secret-free failure line; the shell only needs the non-zero exit.
            System.out.println("FAILFAIL " + t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg));
            System.out.flush();
            System.exit(1);
        }
    }

    private static void dispatch(String[] args) throws Exception {
        switch (args[0]) {
            case "wait" -> wait(args);
            case "dbwait" -> dbwait(args);
            case "dbinit" -> dbinit(args);
            case "setup" -> setup(args);
            case "inflight-login" -> inflightLogin(args);
            case "revoke" -> revoke(args);
            case "traffic" -> traffic(args);
            case "budget" -> budget(args);
            default -> throw new IllegalArgumentException("unknown mode " + args[0]);
        }
    }

    // ------------------------------------------------------------------ modes

    private static void wait(String[] a) throws Exception {
        String base = a[1];
        long timeout = Long.parseLong(a[2]);
        var http = client();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                login(http, base, ADMIN_USER, adminPw());
                System.out.println("WAIT_OK " + base);
                return;
            } catch (Exception e) {
                last = e;
                Thread.sleep(400);
            }
        }
        throw new IllegalStateException("gateway not ready: " + base + " (" + last + ")");
    }

    /** Polls the database with the real JDBC driver until it accepts a connection, then creates no schema. */
    private static void dbwait(String[] a) throws Exception {
        long timeout = Long.parseLong(a[1]);
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(System.getenv("DBTEST_URL"));
        cfg.setUsername(System.getenv("DBTEST_USER"));
        cfg.setPassword(System.getenv("DBTEST_PASS"));
        cfg.setMaximumPoolSize(1);
        cfg.setConnectionTimeout(3000);
        cfg.setInitializationFailTimeout(-1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        Exception last = null;
        try (var db = new HikariDataSource(cfg)) {
            while (System.nanoTime() < deadline) {
                try (Connection c = db.getConnection()) {
                    System.out.println("DB_READY " + c.getMetaData().getDatabaseProductName()
                            + " " + c.getMetaData().getDatabaseProductVersion());
                    return;
                } catch (Exception e) {
                    last = e;
                    Thread.sleep(500);
                }
            }
        }
        throw new IllegalStateException("database not ready (" + last + ")");
    }

    /** One-off schema initialisation using the project's own modular migrator on the target database. */
    private static void dbinit(String[] a) throws Exception {
        try (var db = pool()) {
            try (Connection c = db.getConnection()) {
                var dialect = icu.funkye.clever.persistence.DatabaseDialectResolver.resolve(c, "auto");
                new icu.funkye.clever.persistence.JdbcSchemaMigrator(db, dialect).migrate();
                System.out.println("DBINIT_OK dialect=" + dialect);
            }
        }
    }

    private static void setup(String[] a) throws Exception {
        String gw1 = a[1], upstream = a[2];
        BigDecimal budget = new BigDecimal(a[3]);
        var http = client();
        String admin = login(http, gw1, ADMIN_USER, adminPw());
        String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
        String team = post(http, gw1, "/teams", "{\"name\":\"s436-" + suffix + "\"}", admin).field("id");
        String provider = post(http, gw1, "/teams/" + team + "/llm/providers",
                "{\"name\":\"loopback\",\"base_url\":\"" + upstream + "\",\"secret\":\"private-key\",\"adapter\":\"openai\"}",
                admin).field("id");
        String model = post(http, gw1, "/teams/" + team + "/llm/models",
                "{\"name\":\"chat\",\"provider_id\":\"" + provider + "\",\"provider_model\":\"vendor-native\",\"capability\":\"chat\"}",
                admin).field("id");
        String pricingPath = "/teams/" + team + "/llm/pricing/" + provider + "?model=vendor-native";
        put(http, gw1, pricingPath,
                "{\"version\":0,\"price\":{\"currency\":\"USD\",\"input_per_million\":\"125000\","
                        + "\"cached_input_per_million\":\"125000\",\"output_per_million\":\"125000\",\"hold\":\"1\"}}",
                admin);
        String readBack = get(http, gw1, pricingPath, admin).body();
        for (String expected : new String[] {"\"input_per_million\":\"125000\"", "\"hold\":\"1\"", "\"currency\":\"USD\""})
            if (!readBack.contains(expected)) throw new IllegalStateException("pricing read-back missing " + expected);
        put(http, gw1, "/teams/" + team + "/llm/budget",
                "{\"version\":0,\"currency\":\"USD\",\"daily_limit\":\"" + budget.toPlainString() + "\"}", admin);
        // Independent administrators whose fresh logins are unrelated to the delegated token.
        String admin2User = "admin2-" + suffix;
        post(http, gw1, "/users",
                "{\"username\":\"" + admin2User + "\",\"password\":\"" + adminPw() + "\",\"is_admin\":true}", admin);
        var token = post(http, gw1, "/tokens",
                "{\"name\":\"deleg-" + suffix + "\",\"team_id\":\"" + team + "\",\"permissions\":[\"llm.invoke\"],"
                        + "\"allowed_model_ids\":[\"" + model + "\"]}", admin);
        String jti = token.field("id");
        String bearer = token.field("access_token");
        // A separate, never-revoked delegated token of the same shape is used only for the perf and
        // unrelated-principal phases so throughput is measured against the same live setup.
        var perfToken = post(http, gw1, "/tokens",
                "{\"name\":\"perf-" + suffix + "\",\"team_id\":\"" + team + "\",\"permissions\":[\"llm.invoke\"],"
                        + "\"allowed_model_ids\":[\"" + model + "\"]}", admin);
        String perfBearer = perfToken.field("access_token");
        // Dedicated unrelated principals for the concurrency load: a viewer of the same team and a
        // second administrator that acts on that other user's role. None of them is the token owner.
        String otherViewerUser = "viewer-" + suffix;
        String otherViewer = post(http, gw1, "/users",
                "{\"username\":\"" + otherViewerUser + "\",\"password\":\"" + adminPw() + "\"}", admin).field("id");
        post(http, gw1, "/teams/" + team + "/members",
                "{\"user_id\":\"" + otherViewer + "\",\"role\":\"viewer\"}", admin);
        String otherAdminUser = "admin3-" + suffix;
        String otherAdmin = post(http, gw1, "/users",
                "{\"username\":\"" + otherAdminUser + "\",\"password\":\"" + adminPw() + "\",\"is_admin\":true}", admin)
                .field("id");
        // Only non-secret identifiers are logged; the bearer tokens stay on the (memory-backed) disk.
        java.nio.file.Files.writeString(work("scenario.token"), bearer);
        java.nio.file.Files.writeString(work("perf-token.txt"), perfBearer);
        java.nio.file.Files.writeString(work("perf-team.txt"), team);
        java.nio.file.Files.writeString(work("token-id.txt"), jti);
        java.nio.file.Files.writeString(work("admin2.txt"), admin2User);
        java.nio.file.Files.writeString(work("other-viewer.txt"), otherViewerUser);
        java.nio.file.Files.writeString(work("other-viewer-id.txt"), otherViewer);
        java.nio.file.Files.writeString(work("other-admin.txt"), otherAdminUser);
        java.nio.file.Files.writeString(work("other-admin-id.txt"), otherAdmin);
        System.out.println("SETUP team=" + team + " model=" + model + " token_id=" + jti
                + " admin2=" + admin2User + " viewer=" + otherViewerUser + " admin3=" + otherAdminUser);
    }

    private static void inflightLogin(String[] a) throws Exception {
        String gw1 = a[1], gw2 = a[2], ctl = a[3];
        var http = client();
        String token = readToken();
        String admin2 = read(work("admin2.txt"));
        String team = read(work("perf-team.txt"));
        ledgerBaseline(team);
        resetUpstream(ctl);
        String pre = chatClass(http, gw1, token);
        System.out.println("PRE_LOGIN " + pre);
        requireStatus(pre, "200", "2a pre-login");
        holdUpstream(ctl, 1);
        var sessionSeen = new AtomicBoolean(false);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        String inflight = null;
        try {
            Future<String> f = pool.submit(() -> chatObserved(http, gw1, token));
            awaitHeld(ctl, 1, 15);
            // Log in on gateway 2: this is a fresh session created on the OTHER replica. It must not
            // fence the already-in-flight LLM request on gateway 1.
            String sessionToken = login(http, gw2, admin2, adminPw());
            // Prove the PEER gateway accepts that new session through its own management auth path
            // (a JDBC read). This does not and cannot show that the peer's LLM snapshot has published
            // the session; that limitation is stated explicitly in the output below.
            long confirmDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < confirmDeadline) {
                if (managementSessionAccepted(http, gw1, sessionToken)) {
                    sessionSeen.set(true);
                    break;
                }
                Thread.sleep(100);
            }
            System.out.println("GW1_MGMT_AUTH_ACCEPTS_GW2_SESSION " + sessionSeen.get());
            System.out.println("LLM_SNAPSHOT_PUBLICATION_ON_PEER observed=false"
                    + " note=\"this step only proves the peer gateway's JDBC management authentication accepts"
                    + " the new session; LLM snapshot publication on the peer is NOT directly observed here\"");
            if (!sessionSeen.get())
                throw new IllegalStateException("2a: gateway 1 management auth never accepted the gateway-2 session");
            releaseUpstream(ctl);
            inflight = f.get(30, TimeUnit.SECONDS);
        } finally {
            try { releaseUpstream(ctl); } catch (Exception ignore) { /* already released */ }
            pool.shutdownNow();
            try { pool.awaitTermination(10, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        System.out.println("INFLIGHT_AT_LOGIN " + inflight);
        requireStatus(inflight, "status=200", "2a in-flight request during unrelated login");

        // A spread of requests after the unrelated login, alternating across both replicas.
        var after = new TreeMap<String, Integer>();
        int non200 = 0;
        for (int i = 0; i < 8; i++) {
            String outcome = chatClass(http, i % 2 == 0 ? gw1 : gw2, token);
            after.merge(outcome, 1, Integer::sum);
            if (!outcome.equals("200")) non200++;
        }
        System.out.println("AFTER_LOGIN " + after);
        long hits = upstreamHits(ctl);
        System.out.println("UPSTREAM_HITS " + hits);
        int requests = 2 + 8; // 1 pre + 1 in-flight + 8 after
        if (non200 != 0) throw new IllegalStateException("2a: " + non200 + " non-200 response(s) after login: " + after);
        if (hits != requests)
            throw new IllegalStateException("2a: upstream hits " + hits + " != requests " + requests + " (no retries expected)");
        String ledger = awaitLedgerConsistent(team, requests, 60);
        System.out.println("PHASE inflight-login requests=" + requests + " upstream_hits=" + hits
                + " all_200=true ledger=" + ledger + " OK");
    }

    private static void revoke(String[] a) throws Exception {
        String gw1 = a[1], gw2 = a[2], ctl = a[3];
        var http = client();
        String token = readToken();
        String jti = read(work("token-id.txt"));
        String team = read(work("perf-team.txt"));
        String admin = login(http, gw1, ADMIN_USER, adminPw());
        ledgerBaseline(team);
        resetUpstream(ctl);
        String pre = chatClass(http, gw1, token);
        System.out.println("PRE_REVOKE " + pre);
        requireStatus(pre, "200", "2b pre-revoke");
        holdUpstream(ctl, 1);
        String inFlight = null;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<String> f = pool.submit(() -> chatObserved(http, gw1, token));
            awaitHeld(ctl, 1, 15);
            // The revocation is issued through the OTHER gateway (the real cross-replica case);
            // gateway 1 is the one we observe holding the pre-existing, in-flight request.
            int revStatus = delete(http, gw2, "/tokens/" + jti, admin);
            System.out.println("REVOKE gateway=gw2 status=" + revStatus);
            if (revStatus != 204) throw new IllegalStateException("token revocation did not return 204 but " + revStatus);
            Thread.sleep(2500); // let gateway 1 publish the revocation observed on gateway 2 mid-flight
            releaseUpstream(ctl);
            inFlight = f.get(30, TimeUnit.SECONDS);
        } finally {
            try { releaseUpstream(ctl); } catch (Exception ignore) { /* already released */ }
            pool.shutdownNow();
            try { pool.awaitTermination(10, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        System.out.println("INFLIGHT_AT_REVOKE " + inFlight);
        requireContains(inFlight, "status=409", "2b in-flight-at-revoke");
        requireContains(inFlight, "code=policy_changed", "2b in-flight-at-revoke");
        requireContains(inFlight, "outcome=unknown", "2b in-flight-at-revoke");
        requireContains(inFlight, "x_should_retry=false", "2b in-flight-at-revoke");
        // Both replicas must now reject the revoked token before any upstream dispatch. Use a
        // non-dispatching auth probe (/v1/models) to wait until BOTH have published the revocation,
        // then a real chat on each gateway must be refused with zero upstream dispatch.
        long before = upstreamHits(ctl);
        awaitRevoked(http, gw1, token, 20);
        awaitRevoked(http, gw2, token, 20);
        String next1 = chatDetailed(http, gw1, token);
        String next2 = chatDetailed(http, gw2, token);
        long after = upstreamHits(ctl);
        System.out.println("POST_REVOKE_GW1 " + next1 + " upstream_before=" + before + " upstream_after=" + after);
        System.out.println("POST_REVOKE_GW2 " + next2);
        requireContains(next1, "status=401", "2b gateway 1 after revocation");
        requireContains(next2, "status=401", "2b gateway 2 after revocation");
        if (after != before)
            throw new IllegalStateException("2b: post-revocation refusal reached the upstream: " + before + "->" + after);
        // Exact ledger: PRE_REVOKE and the in-flight request both reached the upstream and each settled
        // exactly one usage row and one spend row (the in-flight one settles SUCCESS with the fixed
        // price because the upstream answered before the stale check rejected the client with 409).
        String ledger = awaitLedgerConsistent(team, 2, 60);
        System.out.println("LEDGER " + ledger);
        System.out.println("PHASE revoke in_flight_409=true post_revoke_401=true upstream_no_dispatch=true ledger=" + ledger + " OK");
    }

    /** Raise only the team's durable daily budget so long loads are not admission-truncated. */
    private static void budget(String[] a) throws Exception {
        String gw1 = a[1];
        String limit = a[2];
        var http = client();
        String admin = login(http, gw1, ADMIN_USER, adminPw());
        String team = read(work("perf-team.txt"));
        String current = get(http, gw1, "/teams/" + team + "/llm/budget", admin).body();
        long version = 0;
        Matcher m = Pattern.compile("\"version\"\\s*:\\s*(\\d+)").matcher(current);
        if (m.find()) version = Long.parseLong(m.group(1));
        put(http, gw1, "/teams/" + team + "/llm/budget",
                "{\"version\":" + version + ",\"currency\":\"USD\",\"daily_limit\":\"" + limit + "\"}", admin);
        System.out.println("BUDGET set daily_limit=" + limit + " from_version=" + version);
    }

    /**
     * Closed-loop load over both gateways against one dedicated perf token. Modes:
     *   without   - steady load, no unrelated session activity.
     *   with      - steady load while one unrelated administrator logs in repeatedly on gateway 2.
     *   unrelated - steady load while unrelated principals change: another administrator logs in on
     *               both replicas and ANOTHER user's team role is granted/revoked live.
     *
     * <p>The session activity is started only AFTER the load has at least one request in flight, so
     * every login and role change happens while concurrent LLM requests are running, for the whole
     * duration of the changes. The role changes touch only the dedicated other user - never the
     * caller's own user, token or grants. If any 409 policy_changed is still observed the driver
     * prints the full report (count, coinciding changes, status distribution, upstream count, ledger)
     * and then throws, so the script exits non-zero. The load is never tuned to hide it.
     */
    private static void traffic(String[] a) throws Exception {
        String gw1 = a[1], gw2 = a[2], ctl = a[3];
        int concurrency = Integer.parseInt(a[4]);
        String mode = a[5];
        boolean withSession = mode.equals("with") || mode.equals("unrelated");
        boolean unrelated = mode.equals("unrelated");
        var http = client();
        String token = read(work("perf-token.txt"));
        String admin2 = read(work("admin2.txt"));
        String otherAdmin = read(work("other-admin.txt"));
        String viewerId = read(work("other-viewer-id.txt"));
        String team = read(work("perf-team.txt"));
        ledgerBaseline(team);
        int perGateway = Math.max(1, concurrency / 2);
        var latencies = new ConcurrentLinkedQueue<Long>();
        var statuses = new ConcurrentLinkedQueue<String>();
        var policyChanged = new AtomicInteger();
        var stop = new AtomicBoolean();
        var logins = new AtomicInteger();
        var changes = new AtomicInteger();
        var sessionError = new AtomicReference<Throwable>();
        var loadReady = new CountDownLatch(1);

        resetUpstream(ctl);
        long hitsBefore = upstreamHits(ctl);
        ExecutorService loadPool = Executors.newVirtualThreadPerTaskExecutor();
        ExecutorService sessionPool = Executors.newVirtualThreadPerTaskExecutor();
        Future<?> sessionFuture = null;
        long wall;
        try {
            if (withSession) {
                sessionFuture = sessionPool.submit(() -> {
                    try {
                        var hc = client();
                        // Do not begin any session/role activity until the LLM load is in flight.
                        loadReady.await();
                        // The actor for role changes is a dedicated second administrator, never the
                        // token owner. It only ever changes OTHER users' roles.
                        String adminToken = login(hc, gw1, otherAdmin, adminPw());
                        while (!stop.get()) {
                            login(hc, gw2, admin2, adminPw());
                            logins.incrementAndGet();
                            if (unrelated) {
                                login(hc, gw1, otherAdmin, adminPw());
                                put(hc, gw2, "/teams/" + team + "/members/" + viewerId + "/role",
                                        "{\"expected_role\":\"viewer\",\"role\":\"developer\"}", adminToken);
                                put(hc, gw2, "/teams/" + team + "/members/" + viewerId + "/role",
                                        "{\"expected_role\":\"developer\",\"role\":\"viewer\"}", adminToken);
                                changes.incrementAndGet();
                            }
                            Thread.sleep(20);
                        }
                    } catch (Throwable t) {
                        sessionError.set(t);
                        stop.set(true);
                    }
                });
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            var gate = new CountDownLatch(1);
            List<Future<?>> loadFutures = new ArrayList<>();
            for (String base : List.of(gw1, gw2)) {
                for (int w = 0; w < perGateway; w++) {
                    loadFutures.add(loadPool.submit(() -> {
                        gate.await();
                        while (System.nanoTime() < deadline) {
                            long t0 = System.nanoTime();
                            String outcome = chatClass(http, base, token);
                            latencies.add(System.nanoTime() - t0);
                            statuses.add(outcome);
                            if (outcome.contains("policy_changed")) policyChanged.incrementAndGet();
                        }
                        return null;
                    }));
                }
            }
            long wallStart = System.nanoTime();
            gate.countDown();
            // Wait until the load has actually dispatched at least one request before starting the
            // unrelated session/role activity, guaranteeing concurrency across every change.
            awaitLoadInFlight(ctl, hitsBefore, statuses, 15);
            loadReady.countDown();
            for (var f : loadFutures) f.get(120, TimeUnit.SECONDS);
            wall = System.nanoTime() - wallStart;
            stop.set(true);
            if (sessionFuture != null) sessionFuture.get(30, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
            loadReady.countDown();
            loadPool.shutdownNow();
            sessionPool.shutdownNow();
            try { loadPool.awaitTermination(10, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            try { sessionPool.awaitTermination(10, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        Throwable se = sessionError.get();
        if (se != null && !(se instanceof InterruptedException)) {
            String m = se.getMessage();
            throw new IllegalStateException("traffic(" + mode + "): login/role-change path failed: "
                    + se.getClass().getSimpleName() + (m == null ? "" : ": " + m));
        }

        long hitsAfter = upstreamHits(ctl);
        long upstreamDelta = hitsAfter - hitsBefore;
        var counts = new TreeMap<String, Integer>();
        for (String s : statuses) counts.merge(s, 1, Integer::sum);
        int n = statuses.size();
        int non200 = n - counts.getOrDefault("200", 0);
        long[] lats = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        int samples = lats.length;
        long p99 = samples == 0 ? 0 : lats[(int) Math.min(samples - 1, Math.round(0.99 * (samples - 1)))];
        double throughput = wall == 0 ? 0 : n / (wall / 1e9);
        String detail = "mode=" + mode + " concurrency=" + (2 * perGateway) + " requests=" + n
                + " statuses=" + counts + " policy_changed=" + policyChanged.get()
                + " upstream_delta=" + upstreamDelta + " logins=" + logins.get() + " changes=" + changes.get()
                + " throughput_rps=" + String.format("%.1f", throughput)
                + " p99_ms=" + String.format("%.2f", p99 / 1e6);
        System.out.println("TRAFFIC " + detail);
        if (unrelated) {
            // Machine-readable verdict for the outer script, emitted even when it is non-zero.
            System.out.println("UNRELATED_POLICY_CHANGED=" + policyChanged.get());
            if (policyChanged.get() > 0 || non200 > 0) {
                String ledgerObserved = ledgerDeltas(team);
                System.out.println("UNRELATED_409_DETAIL mode=" + mode + " policy_changed=" + policyChanged.get()
                        + " coinciding_changes=" + changes.get() + " statuses=" + counts
                        + " upstream_delta=" + upstreamDelta + " ledger=" + ledgerObserved);
            }
        }
        assertTraffic(mode, n, non200, logins.get(), changes.get(), policyChanged.get(), upstreamDelta, counts);
        // Ledger reconciliation: usage rows == the number of requests that actually reached the
        // upstream, attempts == usage (no hidden retries), success == usage, settled spend rows ==
        // usage, pending == 0, and the settled sum == usage x fixed price.
        String ledger = awaitLedgerConsistent(team, n, 60);
        System.out.println("TRAFFIC_LEDGER " + ledger + " upstream_hits=" + upstreamDelta
                + " successes=" + counts.getOrDefault("200", 0) + " policy_changed=" + policyChanged.get());
        System.out.println("PHASE traffic mode=" + mode + " requests=" + n + " all_200=true upstream_hits="
                + upstreamDelta + " logins=" + logins.get() + " changes=" + changes.get() + " OK");
    }

    // ------------------------------------------------------------- assertions

    /**
     * Direct, machine-checkable traffic assertions. Throws with a named, secret-free message on the
     * first violation. Kept side-effect free (only reads its arguments) so the same logic can be
     * exercised locally against synthetic result sets.
     */
    static void assertTraffic(String mode, int requests, int non200, int logins, int changes,
            int policyChanged, long upstreamDelta, Map<String, Integer> statuses) {
        boolean withSession = mode.equals("with") || mode.equals("unrelated");
        boolean unrelated = mode.equals("unrelated");
        if (requests == 0)
            throw new IllegalStateException("traffic(" + mode + "): no requests recorded");
        if (withSession && logins <= 0)
            throw new IllegalStateException("traffic(" + mode + "): no successful unrelated logins observed");
        if (unrelated && changes <= 0)
            throw new IllegalStateException("traffic(" + mode + "): no role changes were performed");
        if (policyChanged != 0)
            throw new IllegalStateException("traffic(" + mode + "): policy_changed=" + policyChanged
                    + " (unrelated role changes still fenced in-flight LLM requests): " + statuses);
        if (non200 != 0)
            throw new IllegalStateException("traffic(" + mode + "): " + non200 + " non-200 response(s): " + statuses);
        if (upstreamDelta != requests)
            throw new IllegalStateException("traffic(" + mode + "): upstream hits " + upstreamDelta
                    + " != requests " + requests + " (no retries expected)");
    }

    private static void requireStatus(String actual, String expected, String what) {
        if (!expected.equals(actual))
            throw new IllegalStateException(what + ": expected " + expected + " but got " + actual);
    }

    private static void requireContains(String actual, String needle, String what) {
        if (actual == null || !actual.contains(needle))
            throw new IllegalStateException(what + ": expected to contain '" + needle + "' but got " + actual);
    }

    /** Waits until the load has dispatched at least one request (a completion or an upstream hit). */
    private static void awaitLoadInFlight(String ctl, long hitsBefore, ConcurrentLinkedQueue<String> statuses,
            long timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (!statuses.isEmpty() || upstreamHits(ctl) > hitsBefore) return;
            Thread.sleep(20);
        }
        throw new IllegalStateException("traffic load never produced an in-flight request");
    }

    // ------------------------------------------------------------- upstream ctl

    private static void resetUpstream(String ctl) throws Exception {
        httpOk(client(), ctl + "/control/reset");
    }

    private static void holdUpstream(String ctl, int n) throws Exception {
        httpOk(client(), ctl + "/control/hold?n=" + n);
    }

    private static void releaseUpstream(String ctl) throws Exception {
        httpOk(client(), ctl + "/control/release");
    }

    private static void awaitHeld(String ctl, int atLeast, long timeoutSeconds) throws Exception {
        var http = client();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            String status = get(http, ctl, "/control/status").body();
            Matcher m = Pattern.compile("\"held\"\\s*:\\s*(\\d+)").matcher(status);
            if (m.find() && Integer.parseInt(m.group(1)) >= atLeast) {
                System.out.println("UPSTREAM_HELD " + status);
                return;
            }
            Thread.sleep(20);
        }
        throw new IllegalStateException("upstream was never held at " + ctl);
    }

    private static long upstreamHits(String ctl) throws Exception {
        String status = get(client(), ctl, "/control/status").body();
        Matcher m = Pattern.compile("\"hits\"\\s*:\\s*(\\d+)").matcher(status);
        if (!m.find()) throw new IllegalStateException("no hits in control status");
        return Long.parseLong(m.group(1));
    }

    // --------------------------------------------------------------- ledger

    /**
     * Wait for the previous phase's asynchronous settlement to finish (no pending spend holds) and
     * then snapshot the current ledger totals as the baseline for the next phase's delta assertions.
     * This prevents a straggler write from a prior phase inflating the next phase's delta.
     */
    private static void ledgerBaseline(String team) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try (var db = pool()) {
            while (System.nanoTime() < deadline) {
                if (ledgerScalar(db, "pending", team) == 0) break;
                Thread.sleep(200);
            }
            if (ledgerScalar(db, "pending", team) != 0)
                throw new IllegalStateException("prior phase ledger still has pending holds");
            java.nio.file.Files.writeString(work("base-usage.txt"), Long.toString(ledgerScalar(db, "usage", team)));
            java.nio.file.Files.writeString(work("base-attempts.txt"), Long.toString(ledgerScalar(db, "attempts", team)));
            java.nio.file.Files.writeString(work("base-success.txt"), Long.toString(ledgerScalar(db, "success", team)));
            java.nio.file.Files.writeString(work("base-spend.txt"), Long.toString(ledgerScalar(db, "spend", team)));
            java.nio.file.Files.writeString(work("base-amount.txt"), ledgerAmount(db, team).toPlainString());
        }
    }

    /** Best-effort, non-throwing ledger delta report used when a phase already failed an assertion. */
    private static String ledgerDeltas(String team) throws Exception {
        long baseUsage = baseVal("base-usage.txt"), baseAttempts = baseVal("base-attempts.txt");
        long baseSuccess = baseVal("base-success.txt"), baseSpend = baseVal("base-spend.txt");
        BigDecimal baseAmount = baseAmount();
        try (var db = pool()) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                if (ledgerScalar(db, "pending", team) == 0) break;
                Thread.sleep(200);
            }
            long usage = ledgerScalar(db, "usage", team) - baseUsage;
            long attempts = ledgerScalar(db, "attempts", team) - baseAttempts;
            long success = ledgerScalar(db, "success", team) - baseSuccess;
            long spend = ledgerScalar(db, "spend", team) - baseSpend;
            long pending = ledgerScalar(db, "pending", team);
            BigDecimal amount = ledgerAmount(db, team).subtract(baseAmount);
            return "usage=" + usage + " attempts=" + attempts + " success=" + success
                    + " spend=" + spend + " pending=" + pending + " amount=" + amount.toPlainString();
        }
    }

    /**
     * Polls the database until the asynchronous accounting settles to the expected deltas since the
     * last baseline or the deadline passes. Invariant asserted for every phase: usage rows == the
     * number of requests that actually reached the upstream (every dispatch settles exactly once),
     * distinct attempts == usage rows (no hidden retries), successful usage rows == usage rows (each
     * upstream completion settles SUCCESS), settled spend rows == usage rows, pending == 0, and the
     * settled amount sum == usage rows x fixed price. Throws with the last observed values on overrun.
     */
    private static String awaitLedgerConsistent(String team, long expHits, long timeoutSeconds) throws Exception {
        long baseUsage = baseVal("base-usage.txt"), baseAttempts = baseVal("base-attempts.txt");
        long baseSuccess = baseVal("base-success.txt"), baseSpend = baseVal("base-spend.txt");
        BigDecimal baseAmount = baseAmount();
        BigDecimal expAmount = FIXED_PRICE.multiply(BigDecimal.valueOf(expHits));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        String last = "";
        try (var db = pool()) {
            while (System.nanoTime() < deadline) {
                long usage = ledgerScalar(db, "usage", team) - baseUsage;
                long attempts = ledgerScalar(db, "attempts", team) - baseAttempts;
                long success = ledgerScalar(db, "success", team) - baseSuccess;
                long spend = ledgerScalar(db, "spend", team) - baseSpend;
                long pending = ledgerScalar(db, "pending", team);
                BigDecimal amount = ledgerAmount(db, team).subtract(baseAmount);
                last = "usage=" + usage + " attempts=" + attempts + " success=" + success
                        + " spend=" + spend + " pending=" + pending + " amount=" + amount.toPlainString();
                if (usage == expHits && attempts == usage && success == usage && spend == usage
                        && pending == 0 && amount.compareTo(expAmount) == 0) {
                    return last + " expected_usage=" + expHits + " expected_attempts=" + expHits
                            + " expected_success=" + expHits + " expected_spend=" + expHits
                            + " expected_pending=0 expected_amount=" + expAmount.toPlainString();
                }
                Thread.sleep(200);
            }
        }
        throw new IllegalStateException("ledger did not settle within " + timeoutSeconds
                + "s (expected usage=" + expHits + "): " + last);
    }

    private static long baseVal(String name) {
        try {
            var p = work(name);
            if (!java.nio.file.Files.exists(p)) return 0;
            String s = java.nio.file.Files.readString(p).trim();
            return s.isEmpty() ? 0 : Long.parseLong(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static BigDecimal baseAmount() {
        try {
            var p = work("base-amount.txt");
            if (!java.nio.file.Files.exists(p)) return BigDecimal.ZERO;
            return new BigDecimal(java.nio.file.Files.readString(p).trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    private static long ledgerScalar(HikariDataSource db, String which, String team) throws Exception {
        String sql = switch (which) {
            case "usage" -> "SELECT COUNT(*) FROM clever_llm_usage WHERE team_id=?";
            case "attempts" -> "SELECT COUNT(DISTINCT request_id) FROM clever_llm_usage WHERE team_id=?";
            case "success" -> "SELECT COUNT(*) FROM clever_llm_usage WHERE team_id=? AND outcome='SUCCESS'";
            case "spend" -> "SELECT COUNT(*) FROM clever_llm_spend WHERE team_id=? AND quote_state='estimated'";
            case "pending" -> "SELECT COUNT(*) FROM clever_llm_spend WHERE team_id=? AND quote_state='pending'";
            default -> throw new IllegalArgumentException("unknown ledger " + which);
        };
        return scalar(db, sql, team);
    }

    private static BigDecimal ledgerAmount(HikariDataSource db, String team) throws Exception {
        return decimal(db,
                "SELECT COALESCE(SUM(estimated_amount),0) FROM clever_llm_spend WHERE team_id=? AND quote_state='estimated'",
                team);
    }

    // --------------------------------------------------------------- helpers

    /** Returns "200" on success, or "<status>_<code>/<outcome>" for failures (never the body). */
    private static String chatClass(HttpClient http, String base, String token) {
        try {
            var resp = sendChat(http, base, token);
            int status = resp.statusCode();
            if (status == 200) return "200";
            String code = "";
            Matcher m = CODE.matcher(resp.body());
            if (m.find()) code = m.group(1);
            Matcher u = OUTCOME.matcher(resp.body());
            if (u.find()) code = code + "/" + u.group(1);
            return status + (code.isEmpty() ? "" : "_" + code);
        } catch (Exception e) {
            return "transport_error_" + e.getClass().getSimpleName();
        }
    }

    /** Same as chatClass but also exposes the x-should-retry header for the 409 check. */
    private static String chatDetailed(HttpClient http, String base, String token) throws Exception {
        var resp = sendChat(http, base, token);
        int status = resp.statusCode();
        if (status == 200) return "status=200";
        String code = "", outcome = "", retry = "absent";
        Matcher m = CODE.matcher(resp.body());
        if (m.find()) code = m.group(1);
        Matcher u = OUTCOME.matcher(resp.body());
        if (u.find()) outcome = u.group(1);
        var retryHdr = resp.headers().firstValue("x-should-retry");
        if (retryHdr.isPresent()) retry = retryHdr.get();
        return "status=" + status + " code=" + code + " outcome=" + outcome + " x_should_retry=" + retry;
    }

    /** The in-flight request observed on gateway 1, reporting status/code/outcome and x-should-retry. */
    private static String chatObserved(HttpClient http, String base, String token) {
        try {
            return chatDetailed(http, base, token);
        } catch (Exception e) {
            return "transport_error_" + e.getClass().getSimpleName();
        }
    }

    /** Waits until a non-dispatching auth probe with the token is rejected (401) by the gateway. */
    private static void awaitRevoked(HttpClient http, String base, String token, long timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (modelsStatus(http, base, token) == 401) {
                System.out.println("REVOCATION_OBSERVED " + base + " status=401");
                return;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("gateway never observed the revocation: " + base);
    }

    /** Non-dispatching authenticated read of /v1/models; returns the HTTP status only. */
    private static int modelsStatus(HttpClient http, String base, String token) {
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/v1/models"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + token)
                    .GET().build();
            return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
        } catch (Exception e) {
            return -1;
        }
    }

    private static HttpResponse<String> sendChat(HttpClient http, String base, String token) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(TBODY)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * True when the given session credential is accepted by the gateway's JDBC management auth
     * ({@code GET /auth/sessions}). This proves the peer's management authentication accepts the new
     * session; it does NOT observe LLM snapshot publication.
     */
    private static boolean managementSessionAccepted(HttpClient http, String base, String sessionToken) {
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/auth/sessions"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + sessionToken)
                    .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static String login(HttpClient http, String base, String user, String password) throws Exception {
        String body = "{\"username\":\"" + user + "\",\"password\":\"" + password + "\"}";
        var req = HttpRequest.newBuilder(URI.create(base + "/auth/login")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IllegalStateException("login failed with status " + resp.statusCode());
        return field(resp.body(), ACCESS);
    }

    private record Resp(String body) {
        String field(String name) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
            if (!m.find()) throw new IllegalStateException("missing field " + name);
            return m.group(1);
        }
    }

    private static Resp post(HttpClient http, String base, String path, String body, String token) throws Exception {
        return send(http, "POST", base + path, body, token, 201);
    }

    private static Resp get(HttpClient http, String base, String path, String token) throws Exception {
        return send(http, "GET", base + path, null, token, 200);
    }

    private static Resp put(HttpClient http, String base, String path, String body, String token) throws Exception {
        return send(http, "PUT", base + path, body, token, 200);
    }

    private static int delete(HttpClient http, String base, String path, String token) throws Exception {
        var rb = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
        if (token != null) rb.header("Authorization", "Bearer " + token);
        rb.DELETE();
        return http.send(rb.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static Resp send(HttpClient http, String method, String url, String body, String token, int expect)
            throws Exception {
        var rb = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json");
        if (token != null) rb.header("Authorization", "Bearer " + token);
        rb.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != expect)
            throw new IllegalStateException(method + " " + url + " returned status " + resp.statusCode()
                    + " (expected " + expect + ")");
        return new Resp(resp.body());
    }

    private static Resp get(HttpClient http, String base, String path) throws Exception {
        return send(http, "GET", base + path, null, null, 200);
    }

    private static void httpOk(HttpClient http, String url) throws Exception {
        var resp = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IllegalStateException("control call returned " + resp.statusCode());
    }

    private static String field(String body, Pattern pattern) {
        Matcher m = pattern.matcher(body);
        if (!m.find()) throw new IllegalStateException("no token in login response");
        return m.group(1);
    }

    private static String adminPw() {
        String v = System.getenv("ADMIN_PW");
        if (v == null || v.isBlank()) throw new IllegalStateException("ADMIN_PW missing");
        return v;
    }

    private static java.nio.file.Path work(String name) {
        String dir = System.getenv("SCENARIO_WORK_DIR");
        if (dir == null || dir.isBlank()) dir = ".";
        return java.nio.file.Path.of(dir).resolve(name);
    }

    private static String read(java.nio.file.Path p) throws Exception {
        return java.nio.file.Files.readString(p).trim();
    }

    private static String readToken() throws Exception {
        return read(work("scenario.token"));
    }

    private static HikariDataSource pool() {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(System.getenv("DBTEST_URL"));
        cfg.setUsername(System.getenv("DBTEST_USER"));
        cfg.setPassword(System.getenv("DBTEST_PASS"));
        cfg.setMaximumPoolSize(3);
        return new HikariDataSource(cfg);
    }

    private static long scalar(javax.sql.DataSource db, String sql, String value) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, value);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static BigDecimal decimal(javax.sql.DataSource db, String sql, String value) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, value);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getBigDecimal(1);
            }
        }
    }
}
