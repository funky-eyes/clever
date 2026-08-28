package icu.funkye.clever.persistence;

import java.util.Set;

/** Service-provider boundary for JDBC product detection and dialect aliases. */
public interface DatabaseDialectProvider {
    DatabaseDialect dialect();

    /** Accepted CLEVER_DB_DIALECT values, normalized to lower-case by the resolver. */
    Set<String> aliases();

    /** True when this provider owns the supplied JDBC product/url pair. */
    boolean matches(String productName, String jdbcUrl);
}
