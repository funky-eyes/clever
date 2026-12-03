package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.persistence.StoreRegistry;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** Reads durable video bindings in the background from the verified primary store. */
public final class JdbcLlmVideoSnapshotLoader {
    private final DataSource primary;

    private JdbcLlmVideoSnapshotLoader(DataSource primary) {
        this.primary = primary;
    }

    public static JdbcLlmVideoSnapshotLoader forVerifiedStores(StoreRegistry stores) {
        var primary = JdbcCompositeSnapshotStoreDomain.verify(stores).primary();
        if (!(stores.require(LlmJobStore.class) instanceof JdbcLlmJobStore jobs) || !jobs.usesDataSource(primary))
            throw new IllegalStateException("Video snapshot store must use the verified JDBC transaction domain");
        return new JdbcLlmVideoSnapshotLoader(primary);
    }

    public Map<String, LlmJobStore.Entry> load() throws SQLException {
        try (var connection = primary.getConnection()) {
            var result = new HashMap<String, LlmJobStore.Entry>();
            for (var entry : JdbcLlmJobStore.loadVideoSnapshot(connection)) {
                if (result.put(entry.id(), entry) != null) throw new SQLException("Duplicate video binding");
            }
            return Map.copyOf(result);
        }
    }
}
