from pathlib import Path

p=Path('core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java')
text=p.read_text()
text=text.replace('import static org.assertj.core.api.Assertions.assertThat;\n\n',
                  'import static org.assertj.core.api.Assertions.assertThat;\n\nimport icu.funkye.clever.mcpapps.AppBridgeSession;\nimport icu.funkye.clever.mcpapps.JdbcAppBridgeSessionStore;\n')
anchor='''        String suffix = UUID.randomUUID().toString().replace("-", "");
        String gatewayId = UUID.randomUUID().toString();
'''
replacement='''        String suffix = UUID.randomUUID().toString().replace("-", "");
        verifyAppBridgePortability(dataSource, suffix);
        String gatewayId = UUID.randomUUID().toString();
'''
if text.count(anchor)!=1: raise SystemExit('suffix anchor mismatch')
text=text.replace(anchor,replacement)
helper='''    private static void verifyAppBridgePortability(DataSource dataSource, String suffix) throws Exception {
        JdbcAppBridgeSessionStore store = new JdbcAppBridgeSessionStore(dataSource);
        String expired1 = "expired-1-" + suffix;
        String expired2 = "expired-2-" + suffix;
        String active = "active-" + suffix;
        store.create(new AppBridgeSession(expired1, "subject", "host-session", "server", "ui://portable/one", 1L, 10L));
        store.create(new AppBridgeSession(expired2, "subject", "host-session", "server", "ui://portable/two", 1L, 20L));
        store.create(new AppBridgeSession(active, "subject", "host-session", "server", "ui://portable/active", 1L, 1000L));

        assertThat(store.findActive(active, "subject", "host-session", 50L)).isPresent();
        assertThat(store.findActive(active, "other-subject", "host-session", 50L)).isEmpty();
        assertThat(store.findActive(active, "subject", "other-host", 50L)).isEmpty();
        assertThat(store.findActive(expired1, "subject", "host-session", 50L)).isEmpty();

        assertThat(store.deleteExpired(50L, 1)).isEqualTo(1);
        assertThat(store.findActive(active, "subject", "host-session", 50L)).isPresent();
        assertThat(store.deleteExpired(50L, 10)).isEqualTo(1);
        assertThat(store.deleteExpired(50L, 10)).isZero();
        assertThat(store.findActive(active, "subject", "host-session", 50L)).isPresent();
        assertThat(store.deleteOwned(active, "other-subject")).isFalse();
        assertThat(store.deleteOwned(active, "subject")).isTrue();
        assertThat(store.findActive(active, "subject", "host-session", 50L)).isEmpty();
    }

'''
marker='''    private static int appliedMigrationCount(DataSource dataSource) throws SQLException {
'''
if text.count(marker)!=1: raise SystemExit('helper anchor mismatch')
text=text.replace(marker,helper+marker)
p.write_text(text)
print('extended real database coverage with AppBridge session semantics')
