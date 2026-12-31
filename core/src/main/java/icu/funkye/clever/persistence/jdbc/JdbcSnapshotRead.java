package icu.funkye.clever.persistence.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;

/** Bounded validation of background reads on a READ COMMITTED pool. */
final class JdbcSnapshotRead {
    private JdbcSnapshotRead() {}

    @FunctionalInterface
    interface Reader<T, E extends Exception> {
        T read(Connection connection) throws E;
    }

    static void requireTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) throw new IllegalArgumentException("A caller-owned transaction is required");
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
            throw new IllegalArgumentException("A READ COMMITTED transaction is required");
    }

    /**
     * A commit may become visible between statements. Compare consecutive observations,
     * allowing one more pass if a write overlapped the first. Never extend the lifetime of
     * a previous snapshot on failure. This cannot detect a change reversed between reads.
     */
    static <T, E extends Exception> T load(DataSource source, Reader<T, E> reader, BiPredicate<T, T> matches)
            throws E, SQLException {
        return load(source, reader, matches, (previous, current) -> current);
    }

    static <T, E extends Exception> T load(
            DataSource source, Reader<T, E> reader, BiPredicate<T, T> matches, BinaryOperator<T> verified)
            throws E, SQLException {
        try (var connection = source.getConnection()) {
            if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
                throw new IllegalStateException("READ COMMITTED isolation required");
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try {
                T previous = reader.read(connection);
                for (int pass = 2; pass <= 3; pass++) {
                    T current = reader.read(connection);
                    T prior = previous;
                    if (ExactSnapshotJson.verifyReads(() -> matches.test(prior, current))) {
                        T result = verified.apply(prior, current);
                        connection.commit();
                        return result;
                    }
                    previous = current;
                }
                throw new SQLException("Snapshot changed during READ COMMITTED refresh");
            } catch (Exception | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }
}
