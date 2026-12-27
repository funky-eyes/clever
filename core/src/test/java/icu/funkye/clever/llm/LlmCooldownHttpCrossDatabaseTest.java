package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheRemoteMediaClientTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the actual HTTP cooldown and plugin path on isolated PostgreSQL and MySQL databases. */
class LlmCooldownHttpCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        verify("POSTGRES", "postgresql");
    }

    @Test
    void mysql() throws Exception {
        verify("MYSQL", "mysql");
    }

    private static void verify(String engine, String dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        var config = LlmHttpPluginCrossDatabaseTest.config(
                url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), dialect);
        LlmCooldownHttpSnapshotTest.verify(config);
        LlmCooldownHttpSnapshotTest.verifyBudgetAfterAccountSkip(config);
        for (boolean database : new boolean[] {false, true}) {
            ApacheRemoteMediaClientTest.verifyAccountRefresh(config, database);
            LlmSpendRoutingHttpTest.verify(config, database);
            LlmRequestQuotaHttpTest.verify(config, database);
            LlmOidcTagBudgetTest.verify(config, database);
        }
    }
}
