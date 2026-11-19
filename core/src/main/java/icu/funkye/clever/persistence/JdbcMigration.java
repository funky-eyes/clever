package icu.funkye.clever.persistence;

/** Versioned migration belonging to one {@link JdbcMigrationModule}. */
public record JdbcMigration(int version, String description, JdbcMigrationStep step) {
    public JdbcMigration {
        if (version <= 0) throw new IllegalArgumentException("migration version must be positive");
        if (description == null || description.isBlank())
            throw new IllegalArgumentException("migration description required");
        if (step == null) throw new IllegalArgumentException("migration step required");
    }
}
