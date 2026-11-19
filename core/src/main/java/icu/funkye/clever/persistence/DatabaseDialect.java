package icu.funkye.clever.persistence;

/**
 * Minimal SQL dialect surface required by Clever's JDBC adapter.
 * Domain services never depend on this type; it is deliberately confined to persistence bootstrap.
 */
public interface DatabaseDialect {
    String id();

    /** SQL fragment used for an automatically generated BIGINT primary key column. */
    String generatedBigintPrimaryKey();

    /** Large text payload suitable for multi-megabyte bounded metadata such as protobuf descriptor sets. */
    default String largeTextType() {
        return "TEXT";
    }
}
