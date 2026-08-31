from pathlib import Path

ROOT = Path('.')

# 1. Make the refresh-lease contract explicit: expiry itself loses ownership, not only takeover.
store_path = ROOT / 'core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthStore.java'
text = store_path.read_text()
old = '''    /** Stores a refresh result only when the caller still owns the lease, and releases that lease atomically. */
    boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) throws Exception;

    /** Deletes an invalid credential only when the caller still owns the refresh lease. */
    boolean deleteTokenIfRefreshLease(String gatewayId, String userId, String leaseId) throws Exception;
'''
new = '''    /**
     * Stores a refresh result only while the caller owns an unexpired lease, then releases that lease atomically.
     * GatewayOAuthToken.updatedAt is the credential publication timestamp used for the expiry fence.
     */
    boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) throws Exception;

    /**
     * Deletes an invalid credential only while the caller owns an unexpired refresh lease. The explicit current
     * time prevents a paused invalid_grant handler from deleting a credential after its ownership window ended.
     */
    boolean deleteTokenIfRefreshLease(
            String gatewayId, String userId, String leaseId, long nowEpochSeconds) throws Exception;
'''
if old not in text:
    raise SystemExit('GatewayOAuthStore refresh lease contract changed')
store_path.write_text(text.replace(old, new, 1))

# 2. JDBC success publication and invalid-grant deletion both check lease_until.
jdbc_path = ROOT / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java'
text = jdbc_path.read_text()
old = '''    @Override
    public boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) throws Exception {
        requireAvailable();
        String sql = """
                UPDATE clever_oauth_token
                SET issuer=?,access_token_enc=?,refresh_token_enc=?,token_type=?,expires_at=?,scopes_json=?,
                    refresh_lease_id=NULL,refresh_lease_until=NULL,updated_at=?
                WHERE gateway_id=? AND user_id=? AND refresh_lease_id=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bindMutableToken(ps, token);
            ps.setString(8, token.gatewayId());
            ps.setString(9, token.userId());
            ps.setString(10, leaseId);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean deleteTokenIfRefreshLease(String gatewayId, String userId, String leaseId) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=? AND refresh_lease_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            ps.setString(3, leaseId);
            return ps.executeUpdate() == 1;
        }
    }
'''
new = '''    @Override
    public boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) throws Exception {
        requireAvailable();
        String sql = """
                UPDATE clever_oauth_token
                SET issuer=?,access_token_enc=?,refresh_token_enc=?,token_type=?,expires_at=?,scopes_json=?,
                    refresh_lease_id=NULL,refresh_lease_until=NULL,updated_at=?
                WHERE gateway_id=? AND user_id=? AND refresh_lease_id=? AND refresh_lease_until>?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bindMutableToken(ps, token);
            ps.setString(8, token.gatewayId());
            ps.setString(9, token.userId());
            ps.setString(10, leaseId);
            ps.setLong(11, token.updatedAt());
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean deleteTokenIfRefreshLease(
            String gatewayId, String userId, String leaseId, long nowEpochSeconds) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=? "
                        + "AND refresh_lease_id=? AND refresh_lease_until>?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            ps.setString(3, leaseId);
            ps.setLong(4, nowEpochSeconds);
            return ps.executeUpdate() == 1;
        }
    }
'''
if old not in text:
    raise SystemExit('JdbcGatewayOAuthStore refresh publication block changed')
jdbc_path.write_text(text.replace(old, new, 1))

# 3. Runtime destructive refresh failure paths use an observation time at the actual delete attempt.
provider_path = ROOT / 'core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java'
text = provider_path.read_text()
old = 'store.deleteTokenIfRefreshLease(gateway.id(), userId, leaseId)'
new = 'store.deleteTokenIfRefreshLease(gateway.id(), userId, leaseId, Instant.now().getEpochSecond())'
count = text.count(old)
if count != 3:
    raise SystemExit(f'expected 3 refresh-lease delete call sites, found {count}')
provider_path.write_text(text.replace(old, new))

# 4. The test store mirrors the production ownership semantics so provider regressions cannot mask expiry bugs.
provider_test_path = ROOT / 'core/src/test/java/icu/funkye/clever/upstream/GatewayOAuthTokenProviderTest.java'
text = provider_test_path.read_text()
old = '''        @Override public synchronized boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) {
            String key = key(token.gatewayId(), token.userId());
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId)) return false;
            tokens.put(key, token);
            leases.remove(key);
            return true;
        }
        @Override public synchronized boolean deleteTokenIfRefreshLease(String gatewayId, String userId, String leaseId) {
            String key = key(gatewayId, userId);
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId)) return false;
            leases.remove(key);
            return tokens.remove(key) != null;
        }
'''
new = '''        @Override public synchronized boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) {
            String key = key(token.gatewayId(), token.userId());
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId) || lease.until <= token.updatedAt()) return false;
            tokens.put(key, token);
            leases.remove(key);
            return true;
        }
        @Override public synchronized boolean deleteTokenIfRefreshLease(
                String gatewayId, String userId, String leaseId, long nowEpochSeconds) {
            String key = key(gatewayId, userId);
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId) || lease.until <= nowEpochSeconds) return false;
            leases.remove(key);
            return tokens.remove(key) != null;
        }
'''
if old not in text:
    raise SystemExit('InMemoryOAuthStore refresh lease methods changed')
provider_test_path.write_text(text.replace(old, new, 1))

# 5. H2 regression: expiry alone fences both publication and invalid-grant deletion; takeover then succeeds.
test_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcGatewayOAuthStoreTest.java'
text = test_path.read_text()
old = '''        assertThat(store.deleteTokenIfAccessToken("gateway-1", "user-1", "access-secret-2")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1")).isEmpty();
        store.saveToken(refreshed);

        // Two independently valid authorization attempts can complete out of order. Starting the successor must
'''
new = '''        assertThat(store.deleteTokenIfAccessToken("gateway-1", "user-1", "access-secret-2")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1")).isEmpty();
        store.saveToken(refreshed);

        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "expired-refresh", 1_800, 1_900)).isTrue();
        GatewayOAuthToken expiredRefresh = new GatewayOAuthToken("gateway-1", "user-1", "https://issuer.example",
                "expired-refresh-must-not-win", "expired-refresh-secret", "Bearer", 12_000L,
                List.of("read"), refreshed.createdAt(), 1_900);
        assertThat(store.saveRefreshedToken(expiredRefresh, "expired-refresh")).isFalse();
        assertThat(store.deleteTokenIfRefreshLease("gateway-1", "user-1", "expired-refresh", 1_900)).isFalse();
        assertThat(store.findToken("gateway-1", "user-1")).get()
                .extracting(GatewayOAuthToken::accessToken).isEqualTo("access-secret-2");
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "refresh-winner", 1_900, 2_000)).isTrue();
        GatewayOAuthToken refreshWinner = new GatewayOAuthToken("gateway-1", "user-1", "https://issuer.example",
                "refresh-winner-access", "refresh-winner-secret", "Bearer", 13_000L,
                List.of("read"), refreshed.createdAt(), 1_901);
        assertThat(store.saveRefreshedToken(refreshWinner, "refresh-winner")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1")).get()
                .extracting(GatewayOAuthToken::accessToken).isEqualTo("refresh-winner-access");
        store.saveToken(refreshed);

        // Two independently valid authorization attempts can complete out of order. Starting the successor must
'''
if old not in text:
    raise SystemExit('JdbcGatewayOAuthStoreTest refresh expiry insertion point changed')
test_path.write_text(text.replace(old, new, 1))

# 6. The real-DB test receives the DCR materializer first; add the refresh expiry contract immediately before it.
cross_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
text = cross_path.read_text()
old = '''            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();

            String portableIssuer = "https://issuer.example/" + suffix;
'''
new = '''            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();

            GatewayOAuthToken refreshBaseline = new GatewayOAuthToken(
                    gatewayId, userId, null, "portable-refresh-baseline", "portable-refresh-secret",
                    "Bearer", 23_000L, java.util.List.of("mcp:read"), 1_100, 1_100);
            oauthStore.saveToken(refreshBaseline);
            assertThat(oauthStore.tryAcquireRefreshLease(
                    gatewayId, userId, "portable-expired-refresh", 1_200, 1_260)).isTrue();
            GatewayOAuthToken expiredRefresh = new GatewayOAuthToken(
                    gatewayId, userId, null, "portable-expired-refresh", "portable-expired-refresh-secret",
                    "Bearer", 24_000L, java.util.List.of("mcp:read"), 1_100, 1_260);
            assertThat(oauthStore.saveRefreshedToken(expiredRefresh, "portable-expired-refresh")).isFalse();
            assertThat(oauthStore.deleteTokenIfRefreshLease(
                    gatewayId, userId, "portable-expired-refresh", 1_260)).isFalse();
            assertThat(oauthStore.findToken(gatewayId, userId)).get()
                    .extracting(GatewayOAuthToken::accessToken).isEqualTo("portable-refresh-baseline");
            assertThat(oauthStore.tryAcquireRefreshLease(
                    gatewayId, userId, "portable-refresh-winner", 1_260, 1_320)).isTrue();
            GatewayOAuthToken refreshWinner = new GatewayOAuthToken(
                    gatewayId, userId, null, "portable-refresh-winner", "portable-refresh-winner-secret",
                    "Bearer", 25_000L, java.util.List.of("mcp:read"), 1_100, 1_261);
            assertThat(oauthStore.saveRefreshedToken(refreshWinner, "portable-refresh-winner")).isTrue();
            assertThat(oauthStore.findToken(gatewayId, userId)).get()
                    .extracting(GatewayOAuthToken::accessToken).isEqualTo("portable-refresh-winner");
            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();

            String portableIssuer = "https://issuer.example/" + suffix;
'''
if old not in text:
    raise SystemExit('JdbcCrossDatabaseIntegrationTest refresh expiry insertion point changed; apply DCR materializer first')
cross_path.write_text(text.replace(old, new, 1))

print('hardened OAuth refresh publication and destructive failure paths against lease expiry')
