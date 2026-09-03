from pathlib import Path


def write(path, content):
    p = Path(path); p.parent.mkdir(parents=True, exist_ok=True); p.write_text(content)


def replace_once(path, old, new):
    p = Path(path); text = p.read_text()
    if text.count(old) != 1: raise SystemExit(f"anchor changed in {path}: {old[:140]!r}")
    p.write_text(text.replace(old, new, 1))


write("core/src/main/java/icu/funkye/clever/governance/ToolCircuitBreakerStore.java", r'''package icu.funkye.clever.governance;

/** Distributed per-tool circuit breaker state shared by all Clever replicas. */
public interface ToolCircuitBreakerStore {
    record Policy(double errorRateThreshold, int windowSeconds, int minCalls,
                  int consecutiveFailureThreshold, int cooldownSeconds) {
        public Policy {
            if (!Double.isFinite(errorRateThreshold) || errorRateThreshold < 0.0 || errorRateThreshold > 1.0)
                throw new IllegalArgumentException("error_rate_threshold must be between 0 and 1");
            if (windowSeconds < 1 || windowSeconds > 86_400) throw new IllegalArgumentException("window_seconds must be between 1 and 86400");
            if (minCalls < 1 || minCalls > 1_000_000) throw new IllegalArgumentException("min_calls must be between 1 and 1000000");
            if (consecutiveFailureThreshold < 1 || consecutiveFailureThreshold > 1_000_000)
                throw new IllegalArgumentException("consecutive_failure_threshold must be between 1 and 1000000");
            if (cooldownSeconds < 1 || cooldownSeconds > 86_400) throw new IllegalArgumentException("cooldown_seconds must be between 1 and 86400");
        }
    }
    enum State { CLOSED, OPEN, HALF_OPEN }
    record Permit(boolean allowed, State state, long retryAtEpochMillis) { }
    record Snapshot(State state, int callsInWindow, int failuresInWindow, int consecutiveFailures,
                    long openUntilEpochMillis, long probeStartedAtEpochMillis) { }

    Permit acquire(String scopeKey, Policy policy, long nowEpochMillis) throws Exception;
    Snapshot record(String scopeKey, Policy policy, long nowEpochMillis, boolean success) throws Exception;
    Snapshot snapshot(String scopeKey, Policy policy, long nowEpochMillis) throws Exception;
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/ToolCircuitBreakerJdbcModule.java", r'''package icu.funkye.clever.persistence;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolCircuitBreakerStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Rolling-window distributed Tool circuit breaker persistence. */
public final class ToolCircuitBreakerJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "tool-circuit-breaker"; }
    @Override public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(ToolCircuitBreakerStore.class, new JdbcToolCircuitBreakerStore(context.dataSource()));
    }
    @Override public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "tool circuit breaker", ToolCircuitBreakerJdbcModule::createSchema));
    }
    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_tool_circuit_state (
                      scope_key VARCHAR(64) NOT NULL PRIMARY KEY,
                      state VARCHAR(16) NOT NULL,
                      consecutive_failures INTEGER NOT NULL,
                      open_until BIGINT NOT NULL,
                      probe_started_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_tool_circuit_event (
                      event_id VARCHAR(64) NOT NULL PRIMARY KEY,
                      scope_key VARCHAR(64) NOT NULL,
                      event_at BIGINT NOT NULL,
                      success BOOLEAN NOT NULL
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS clever_tool_circuit_event_scope_idx ON clever_tool_circuit_event(scope_key,event_at)");
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolCircuitBreakerStore.java", r'''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;

/** JDBC rolling event window plus a row-locked distributed breaker state machine. */
public final class JdbcToolCircuitBreakerStore implements ToolCircuitBreakerStore {
    private final DataSource dataSource;
    public JdbcToolCircuitBreakerStore(DataSource dataSource) { this.dataSource = java.util.Objects.requireNonNull(dataSource); }

    @Override public Permit acquire(String rawScope, Policy policy, long now) throws Exception {
        String scope = scope(rawScope); java.util.Objects.requireNonNull(policy, "policy");
        for (;;) {
            try (Connection connection = dataSource.getConnection()) {
                boolean old = connection.getAutoCommit(); connection.setAutoCommit(false);
                try {
                    Row row = lock(connection, scope);
                    if (row == null) { connection.rollback(); connection.setAutoCommit(old); ensureState(scope, now); continue; }
                    long cooldown = policy.cooldownSeconds() * 1000L;
                    if (row.state == State.OPEN) {
                        if (now < row.openUntil) { connection.commit(); connection.setAutoCommit(old); return new Permit(false, State.OPEN, row.openUntil); }
                        row = new Row(State.HALF_OPEN, row.consecutiveFailures, 0L, now, now);
                        save(connection, scope, row); connection.commit(); connection.setAutoCommit(old);
                        return new Permit(true, State.HALF_OPEN, 0L);
                    }
                    if (row.state == State.HALF_OPEN) {
                        if (row.probeStartedAt > 0 && now - row.probeStartedAt <= cooldown) {
                            connection.commit(); connection.setAutoCommit(old); return new Permit(false, State.HALF_OPEN, now + 1000L);
                        }
                        Row reopened = new Row(State.OPEN, row.consecutiveFailures, now + cooldown, 0L, now);
                        save(connection, scope, reopened); connection.commit(); connection.setAutoCommit(old);
                        return new Permit(false, State.OPEN, reopened.openUntil);
                    }
                    connection.commit(); connection.setAutoCommit(old); return new Permit(true, State.CLOSED, 0L);
                } catch (Exception failure) { connection.rollback(); connection.setAutoCommit(old); throw failure; }
            }
        }
    }

    @Override public Snapshot record(String rawScope, Policy policy, long now, boolean success) throws Exception {
        String scope = scope(rawScope); java.util.Objects.requireNonNull(policy, "policy");
        for (;;) {
            try (Connection connection = dataSource.getConnection()) {
                boolean old = connection.getAutoCommit(); connection.setAutoCommit(false);
                try {
                    Row row = lock(connection, scope);
                    if (row == null) { connection.rollback(); connection.setAutoCommit(old); ensureState(scope, now); continue; }
                    long cutoff = now - policy.windowSeconds() * 1000L;
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM clever_tool_circuit_event WHERE scope_key=? AND event_at<?")) {
                        delete.setString(1, scope); delete.setLong(2, cutoff); delete.executeUpdate();
                    }
                    try (PreparedStatement insert = connection.prepareStatement("INSERT INTO clever_tool_circuit_event(event_id,scope_key,event_at,success) VALUES (?,?,?,?)")) {
                        insert.setString(1, UUID.randomUUID().toString()); insert.setString(2, scope); insert.setLong(3, now); insert.setBoolean(4, success); insert.executeUpdate();
                    }
                    Counts counts = counts(connection, scope);
                    int consecutive = success ? 0 : Math.min(Integer.MAX_VALUE, row.consecutiveFailures + 1);
                    State state = row.state; long openUntil = row.openUntil; long probe = row.probeStartedAt;
                    long cooldown = policy.cooldownSeconds() * 1000L;
                    if (state == State.HALF_OPEN) {
                        if (success) { state = State.CLOSED; consecutive = 0; openUntil = 0; probe = 0; }
                        else { state = State.OPEN; openUntil = now + cooldown; probe = 0; }
                    } else if (state == State.CLOSED) {
                        double rate = counts.calls == 0 ? 0.0 : (double) counts.failures / counts.calls;
                        if ((!success && consecutive >= policy.consecutiveFailureThreshold())
                                || (counts.calls >= policy.minCalls() && rate >= policy.errorRateThreshold())) {
                            state = State.OPEN; openUntil = now + cooldown; probe = 0;
                        }
                    }
                    Row updated = new Row(state, consecutive, openUntil, probe, now); save(connection, scope, updated);
                    Snapshot result = new Snapshot(state, counts.calls, counts.failures, consecutive, openUntil, probe);
                    connection.commit(); connection.setAutoCommit(old); return result;
                } catch (Exception failure) { connection.rollback(); connection.setAutoCommit(old); throw failure; }
            }
        }
    }

    @Override public Snapshot snapshot(String rawScope, Policy policy, long now) throws Exception {
        String scope = scope(rawScope); java.util.Objects.requireNonNull(policy, "policy");
        try (Connection connection = dataSource.getConnection()) {
            Row row = read(connection, scope);
            if (row == null) return new Snapshot(State.CLOSED, 0, 0, 0, 0, 0);
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM clever_tool_circuit_event WHERE scope_key=? AND event_at<?")) {
                delete.setString(1, scope); delete.setLong(2, now - policy.windowSeconds() * 1000L); delete.executeUpdate();
            }
            Counts counts = counts(connection, scope);
            return new Snapshot(row.state, counts.calls, counts.failures, row.consecutiveFailures, row.openUntil, row.probeStartedAt);
        }
    }

    private void ensureState(String scope, long now) throws Exception {
        try (Connection connection = dataSource.getConnection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO clever_tool_circuit_state(scope_key,state,consecutive_failures,open_until,probe_started_at,updated_at) VALUES (?,?,?,?,?,?)")) {
            insert.setString(1, scope); insert.setString(2, State.CLOSED.name()); insert.setInt(3, 0); insert.setLong(4, 0); insert.setLong(5, 0); insert.setLong(6, now);
            try { insert.executeUpdate(); }
            catch (SQLException race) { if (read(connection, scope) == null) throw race; }
        }
    }
    private static Row lock(Connection c, String scope) throws SQLException { return select(c, scope, true); }
    private static Row read(Connection c, String scope) throws SQLException { return select(c, scope, false); }
    private static Row select(Connection c, String scope, boolean lock) throws SQLException {
        String sql = "SELECT state,consecutive_failures,open_until,probe_started_at,updated_at FROM clever_tool_circuit_state WHERE scope_key=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement s = c.prepareStatement(sql)) { s.setString(1, scope); try (ResultSet r=s.executeQuery()) {
            return r.next() ? new Row(State.valueOf(r.getString(1)), r.getInt(2), r.getLong(3), r.getLong(4), r.getLong(5)) : null; } }
    }
    private static void save(Connection c, String scope, Row row) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE clever_tool_circuit_state SET state=?,consecutive_failures=?,open_until=?,probe_started_at=?,updated_at=? WHERE scope_key=?")) {
            s.setString(1,row.state.name()); s.setInt(2,row.consecutiveFailures); s.setLong(3,row.openUntil); s.setLong(4,row.probeStartedAt); s.setLong(5,row.updatedAt); s.setString(6,scope);
            if (s.executeUpdate()!=1) throw new SQLException("tool circuit state disappeared");
        }
    }
    private static Counts counts(Connection c, String scope) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*),SUM(CASE WHEN success=FALSE THEN 1 ELSE 0 END) FROM clever_tool_circuit_event WHERE scope_key=?")) {
            s.setString(1,scope); try(ResultSet r=s.executeQuery()){ r.next(); return new Counts(r.getInt(1),r.getInt(2)); }
        }
    }
    private static String scope(String value) { if(value==null||value.isBlank()||value.length()>64) throw new IllegalArgumentException("scope key is invalid"); return value.trim(); }
    private record Row(State state,int consecutiveFailures,long openUntil,long probeStartedAt,long updatedAt){}
    private record Counts(int calls,int failures){}
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java", r'''package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** ContextForge-compatible per-tool circuit breaker backed by shared JDBC state. */
public final class CircuitBreakerPlugin implements CleverPlugin {
    private final ToolCircuitBreakerStore store;
    public CircuitBreakerPlugin(ToolCircuitBreakerStore store) { this.store = java.util.Objects.requireNonNull(store); }
    @Override public String name(){ return "CircuitBreaker"; }
    @Override public String description(){ return "Distributed per-tool rolling-window circuit breaker"; }
    @Override public String author(){ return "Clever"; }
    @Override public String version(){ return "1.0.0"; }
    @Override public Set<PluginHook> hooks(){ return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE); }
    @Override public Set<String> tags(){ return Set.of("resilience","circuit-breaker"); }
    @Override public PluginMode mode(){ return PluginMode.DISABLED; }
    @Override public int priority(){ return 70; }

    @Override public List<String> validateToolBindingConfig(JsonNode config) {
        try { Config.parse(config, null); return List.of(); }
        catch (IllegalArgumentException invalid) { return List.of(invalid.getMessage()); }
    }
    @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode config) {
        Config cfg = Config.parse(config, context.toolName());
        try {
            var permit = store.acquire(scope(context), cfg.policy(), System.currentTimeMillis());
            if (!permit.allowed()) return PluginDecision.deny(permit.state() == ToolCircuitBreakerStore.State.HALF_OPEN
                    ? "Circuit half-open probe in progress" : "Circuit open");
            return PluginDecision.allow(context.arguments());
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("circuit breaker store unavailable", e); }
    }
    @Override public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        Config cfg = Config.parse(config, context.toolName());
        boolean success = context.result() == null || !context.result().path("isError").asBoolean(false);
        try { store.record(scope(context), cfg.policy(), System.currentTimeMillis(), success); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("circuit breaker store unavailable", e); }
        return PluginDecision.allow(context.result());
    }
    private static String scope(ToolPreInvokeContext c){ return StableKeyHash.composite(c.activeTeamId()==null?"*":c.activeTeamId(), c.toolName()); }
    private static String scope(ToolPostInvokeContext c){ return StableKeyHash.composite(c.activeTeamId()==null?"*":c.activeTeamId(), c.toolName()); }

    private record Config(double errorRateThreshold,int windowSeconds,int minCalls,int consecutiveFailureThreshold,int cooldownSeconds){
        ToolCircuitBreakerStore.Policy policy(){ return new ToolCircuitBreakerStore.Policy(errorRateThreshold,windowSeconds,minCalls,consecutiveFailureThreshold,cooldownSeconds); }
        static Config parse(JsonNode node,String tool){
            if(node==null||!node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            JsonNode effective=node;
            JsonNode overrides=node.get("tool_overrides");
            if(tool!=null&&overrides!=null&&overrides.isObject()&&overrides.has(tool)){
                JsonNode override=overrides.get(tool); if(!override.isObject()) throw new IllegalArgumentException("tool_overrides values must be objects");
                var merged=((com.fasterxml.jackson.databind.node.ObjectNode)node.deepCopy());
                override.fields().forEachRemaining(e->merged.set(e.getKey(),e.getValue().deepCopy())); effective=merged;
            } else if(overrides!=null&&!overrides.isObject()) throw new IllegalArgumentException("tool_overrides must be an object");
            double rate=number(effective,"error_rate_threshold",0.5,0,1);
            int window=integer(effective,"window_seconds",60,1,86400);
            int min=integer(effective,"min_calls",10,1,1_000_000);
            int consecutive=integer(effective,"consecutive_failure_threshold",5,1,1_000_000);
            int cooldown=integer(effective,"cooldown_seconds",60,1,86400);
            return new Config(rate,window,min,consecutive,cooldown);
        }
        private static double number(JsonNode n,String f,double d,double min,double max){ JsonNode v=n.get(f); if(v==null||v.isNull())return d; if(!v.isNumber())throw new IllegalArgumentException(f+" must be numeric"); double x=v.doubleValue(); if(!Double.isFinite(x)||x<min||x>max)throw new IllegalArgumentException(f+" is out of range"); return x; }
        private static int integer(JsonNode n,String f,int d,int min,int max){ JsonNode v=n.get(f); if(v==null||v.isNull())return d; if(!v.canConvertToInt())throw new IllegalArgumentException(f+" must be an integer"); int x=v.intValue(); if(x<min||x>max)throw new IllegalArgumentException(f+" is out of range"); return x; }
    }
}
''')

replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''import icu.funkye.clever.governance.GatewayGovernanceStore;
''',
'''import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.governance.ToolCircuitBreakerStore;
''')
replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;
''',
'''import icu.funkye.clever.plugins.builtin.CircuitBreakerPlugin;
import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;
''')
replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''        configuredPlugins.add(new RetryWithBackoffPlugin());
        if (rateLimitStore != null) {
''',
'''        configuredPlugins.add(new RetryWithBackoffPlugin());
        ToolCircuitBreakerStore toolCircuitBreakerStore = stores.find(ToolCircuitBreakerStore.class).orElse(null);
        if (toolCircuitBreakerStore != null) configuredPlugins.add(new CircuitBreakerPlugin(toolCircuitBreakerStore));
        if (rateLimitStore != null) {
''')

for service_file in [
 "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcStoreModule",
 "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcMigrationModule"]:
    p=Path(service_file); text=p.read_text(); line="icu.funkye.clever.persistence.ToolCircuitBreakerJdbcModule\n"
    if line not in text: p.write_text(text+("" if text.endswith("\n") else "\n")+line)

write("core/src/test/java/icu/funkye/clever/persistence/JdbcToolCircuitBreakerStoreTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolCircuitBreakerStore;
import java.io.PrintWriter; import java.sql.*; import java.util.List; import java.util.logging.Logger; import javax.sql.DataSource; import org.junit.jupiter.api.Test;

class JdbcToolCircuitBreakerStoreTest {
 @Test void consecutiveFailuresOpenAndSuccessfulHalfOpenProbeCloses() throws Exception {
  DataSource ds=ds("cb_consecutive"); migrate(ds); ToolCircuitBreakerStore store=new JdbcToolCircuitBreakerStore(ds);
  var policy=new ToolCircuitBreakerStore.Policy(1.0,60,100,2,1); long now=10000;
  assertThat(store.acquire("scope",policy,now).allowed()).isTrue(); store.record("scope",policy,now,false);
  store.record("scope",policy,now+1,false); var blocked=store.acquire("scope",policy,now+2);
  assertThat(blocked.allowed()).isFalse(); assertThat(blocked.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
  long probeAt=blocked.retryAtEpochMillis()+1; assertThat(store.acquire("scope",policy,probeAt).state()).isEqualTo(ToolCircuitBreakerStore.State.HALF_OPEN);
  assertThat(store.acquire("scope",policy,probeAt+1).allowed()).isFalse(); store.record("scope",policy,probeAt+2,true);
  assertThat(store.acquire("scope",policy,probeAt+3).allowed()).isTrue();
 }
 @Test void rollingErrorRateOpensAfterMinimumCalls() throws Exception {
  DataSource ds=ds("cb_rate"); migrate(ds); ToolCircuitBreakerStore store=new JdbcToolCircuitBreakerStore(ds);
  var policy=new ToolCircuitBreakerStore.Policy(0.5,60,4,99,10); long now=20000;
  store.record("scope",policy,now,true); store.record("scope",policy,now+1,false); store.record("scope",policy,now+2,true); store.record("scope",policy,now+3,false);
  var snap=store.snapshot("scope",policy,now+4); assertThat(snap.callsInWindow()).isEqualTo(4); assertThat(snap.failuresInWindow()).isEqualTo(2); assertThat(snap.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
 }
 private static void migrate(DataSource ds)throws Exception{new JdbcSchemaMigrator(ds,StandardDatabaseDialect.MYSQL,List.of(new ToolCircuitBreakerJdbcModule())).migrate();}
 private static DataSource ds(String n){return new D("jdbc:h2:mem:"+n+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");}
 private record D(String url) implements DataSource{public Connection getConnection()throws SQLException{return DriverManager.getConnection(url,"sa","");}public Connection getConnection(String u,String p)throws SQLException{return DriverManager.getConnection(url,u,p);}public PrintWriter getLogWriter(){return DriverManager.getLogWriter();}public void setLogWriter(PrintWriter o){DriverManager.setLogWriter(o);}public void setLoginTimeout(int s){DriverManager.setLoginTimeout(s);}public int getLoginTimeout(){return DriverManager.getLoginTimeout();}public Logger getParentLogger()throws SQLFeatureNotSupportedException{throw new SQLFeatureNotSupportedException();}public<T>T unwrap(Class<T>c)throws SQLException{throw new SQLException("not wrapper");}public boolean isWrapperFor(Class<?>c){return false;}}
}
''')

write("core/src/test/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPluginTest.java", r'''package icu.funkye.clever.plugins.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper; import icu.funkye.clever.governance.ToolCircuitBreakerStore; import icu.funkye.clever.plugins.*; import java.util.concurrent.atomic.AtomicInteger; import org.junit.jupiter.api.Test;
class CircuitBreakerPluginTest {
 private static final ObjectMapper JSON=new ObjectMapper();
 @Test void boundConfigBlocksWhenStoreOpens() throws Exception { FakeStore store=new FakeStore(); CircuitBreakerPlugin p=new CircuitBreakerPlugin(store); var cfg=JSON.readTree("{\"consecutive_failure_threshold\":2}"); assertThat(p.validateToolBindingConfig(cfg)).isEmpty(); var ctx=new ToolPreInvokeContext("search",JSON.createObjectNode(),"u","session",java.util.Set.of(),java.util.Set.of("t"),"s","model","t"); assertThat(p.onToolPreInvoke(ctx,cfg).allowed()).isTrue(); store.open=true; assertThat(p.onToolPreInvoke(ctx,cfg).allowed()).isFalse(); }
 private static final class FakeStore implements ToolCircuitBreakerStore { boolean open; AtomicInteger records=new AtomicInteger(); public Permit acquire(String k,Policy p,long n){return open?new Permit(false,State.OPEN,n+1000):new Permit(true,State.CLOSED,0);} public Snapshot record(String k,Policy p,long n,boolean s){records.incrementAndGet();return new Snapshot(State.CLOSED,1,s?0:1,s?0:1,0,0);} public Snapshot snapshot(String k,Policy p,long n){return new Snapshot(State.CLOSED,0,0,0,0,0);} }
}
''')
