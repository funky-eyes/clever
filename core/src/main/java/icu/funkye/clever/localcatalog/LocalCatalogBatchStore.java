package icu.funkye.clever.localcatalog;

import java.util.List;
import java.util.Objects;

/**
 * Optional stronger consistency boundary for catalog providers that can commit multiple Tool mutations atomically.
 *
 * <p>The regular {@link LocalCatalogStore} deliberately stays small so non-JDBC providers are not forced to
 * implement transactions. Importers that need all-or-nothing semantics can detect this capability and fail closed
 * rather than silently leaving a partial catalog when a provider cannot offer it.</p>
 */
public interface LocalCatalogBatchStore {
    /**
     * Applies the writes in order and commits them as one atomic unit. Implementations must roll back the complete
     * unit if any create/update fails. The returned records correspond one-for-one with {@code writes} and contain
     * the committed versions.
     */
    List<LocalToolRecord> writeToolsAtomically(List<ToolWrite> writes) throws Exception;

    /**
     * Applies the writes and durably enqueues their Tool list invalidations in the same transaction.
     * Providers without notification integration may retain the regular atomic-write behavior.
     */
    default List<LocalToolRecord> writeToolsAtomicallyAndEnqueueNotifications(List<ToolWrite> writes) throws Exception {
        return writeToolsAtomically(writes);
    }

    default boolean supportsTransactionalBatchNotifications() {
        return false;
    }

    record ToolWrite(LocalToolRecord value, boolean create, long expectedVersion) {
        public ToolWrite {
            Objects.requireNonNull(value, "value");
            if (create && expectedVersion >= 0) {
                throw new IllegalArgumentException("create write must use a negative expectedVersion");
            }
            if (!create && expectedVersion < 0) {
                throw new IllegalArgumentException("update write requires a non-negative expectedVersion");
            }
        }

        public static ToolWrite create(LocalToolRecord value) {
            return new ToolWrite(value, true, -1L);
        }

        public static ToolWrite update(LocalToolRecord value, long expectedVersion) {
            return new ToolWrite(value, false, expectedVersion);
        }
    }
}
