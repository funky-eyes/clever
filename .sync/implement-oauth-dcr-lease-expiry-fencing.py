from pathlib import Path

ROOT = Path('.')

# Fence DCR credential publication on both lease identity and lease expiry.
jdbc_path = ROOT / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java'
text = jdbc_path.read_text()
old = '''                if (!ownsRegistrationLease(c, client.gatewayId(), hash, leaseId)) {\n                    c.commit();\n                    return false;\n                }\n'''
new = '''                if (!ownsUnexpiredRegistrationLease(c, client, hash, leaseId)) {\n                    c.commit();\n                    return false;\n                }\n'''
if old not in text:
    raise SystemExit('registration lease save guard changed')
text = text.replace(old, new, 1)

old = '''    private boolean ownsRegistrationLease(Connection c, String gatewayId, String issuerHash, String leaseId)\n            throws Exception {\n        try (PreparedStatement ps = c.prepareStatement(\n                "SELECT lease_id FROM clever_oauth_registration_lease WHERE gateway_id=? AND issuer_hash=? FOR UPDATE")) {\n            ps.setString(1, gatewayId);\n            ps.setString(2, issuerHash);\n            try (ResultSet rs = ps.executeQuery()) {\n                return rs.next() && leaseId.equals(rs.getString(1));\n            }\n        }\n    }\n'''
new = '''    private boolean ownsUnexpiredRegistrationLease(\n            Connection c, RegisteredOAuthClient client, String issuerHash, String leaseId) throws Exception {\n        try (PreparedStatement ps = c.prepareStatement(\n                "SELECT lease_id,lease_until FROM clever_oauth_registration_lease "\n                        + "WHERE gateway_id=? AND issuer_hash=? FOR UPDATE")) {\n            ps.setString(1, client.gatewayId());\n            ps.setString(2, issuerHash);\n            try (ResultSet rs = ps.executeQuery()) {\n                // registered.updatedAt is captured after the DCR response is fully validated. A response that\n                // completed at/after lease expiry is not owned even when no peer has taken the row over yet.\n                return rs.next() && leaseId.equals(rs.getString(1)) && rs.getLong(2) > client.updatedAt();\n            }\n        }\n    }\n'''
if old not in text:
    raise SystemExit('registration lease ownership helper changed')
jdbc_path.write_text(text.replace(old, new, 1))

# H2 regression stays in the existing test so the full-suite cardinality remains stable.
test_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcGatewayOAuthStoreTest.java'
text = test_path.read_text()
old = '''        store.releaseRegistrationLease("gateway-1", "https://issuer.example", "wrong-owner");\n        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-3", 202, 262)).isFalse();\n        // Lease takeover fences the slow former owner from publishing a stale DCR result.\n        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-2", 261, 321)).isTrue();\n'''
new = '''        store.releaseRegistrationLease("gateway-1", "https://issuer.example", "wrong-owner");\n        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-3", 202, 262)).isFalse();\n        // Expiry itself is a fencing event. A paused owner must not publish merely because no peer has taken over yet.\n        RegisteredOAuthClient expiredOwner = new RegisteredOAuthClient("gateway-1", "https://issuer.example",\n                "dcr-expired-owner", "dcr-expired-secret", registered.redirectUris(), registered.grantTypes(),\n                registered.responseTypes(), registered.scopes(), registered.tokenEndpointAuthMethod(),\n                null, null, null, registered.createdAt(), 260);\n        assertThat(store.saveRegisteredClientIfRegistrationLease(expiredOwner, "dcr-lease-1")).isFalse();\n        assertThat(store.listRegisteredClients("gateway-1")).singleElement()\n                .extracting(RegisteredOAuthClientMetadata::clientId).isEqualTo("dcr-client");\n        // Lease takeover independently fences the slow former owner from publishing a stale DCR result.\n        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-2", 261, 321)).isTrue();\n'''
if old not in text:
    raise SystemExit('JdbcGatewayOAuthStoreTest DCR lease insertion point changed')
test_path.write_text(text.replace(old, new, 1))

# Exercise the expiry fence and a successor publication on both accepted real database engines.
cross_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
text = cross_path.read_text()
old = '''import icu.funkye.clever.oauth.GatewayOAuthToken;\nimport icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\n'''
new = '''import icu.funkye.clever.oauth.GatewayOAuthToken;\nimport icu.funkye.clever.oauth.RegisteredOAuthClient;\nimport icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\n'''
if old not in text:
    raise SystemExit('JdbcCrossDatabaseIntegrationTest OAuth import point changed')
text = text.replace(old, new, 1)

old = '''            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();\n\n            String audienceHash = "e".repeat(64);\n'''
new = '''            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();\n\n            String portableIssuer = "https://issuer.example/" + suffix;\n            assertThat(oauthStore.tryAcquireRegistrationLease(\n                    gatewayId, portableIssuer, "portable-dcr-expired", 1_000, 1_060)).isTrue();\n            RegisteredOAuthClient expiredRegistration = new RegisteredOAuthClient(\n                    gatewayId, portableIssuer, "portable-must-not-publish", "portable-expired-secret",\n                    java.util.List.of("https://clever.example/oauth/callback"),\n                    java.util.List.of("authorization_code"), java.util.List.of("code"),\n                    java.util.List.of("mcp:read"), "client_secret_basic", null, null, null, 1_000, 1_060);\n            assertThat(oauthStore.saveRegisteredClientIfRegistrationLease(\n                    expiredRegistration, "portable-dcr-expired")).isFalse();\n            assertThat(oauthStore.findRegisteredClient(gatewayId, portableIssuer)).isEmpty();\n            assertThat(oauthStore.tryAcquireRegistrationLease(\n                    gatewayId, portableIssuer, "portable-dcr-winner", 1_060, 1_120)).isTrue();\n            RegisteredOAuthClient winningRegistration = new RegisteredOAuthClient(\n                    gatewayId, portableIssuer, "portable-dcr-winner", "portable-winner-secret",\n                    expiredRegistration.redirectUris(), expiredRegistration.grantTypes(),\n                    expiredRegistration.responseTypes(), expiredRegistration.scopes(),\n                    expiredRegistration.tokenEndpointAuthMethod(), null, null, null, 1_000, 1_061);\n            assertThat(oauthStore.saveRegisteredClientIfRegistrationLease(\n                    winningRegistration, "portable-dcr-winner")).isTrue();\n            assertThat(oauthStore.findRegisteredClient(gatewayId, portableIssuer)).get()\n                    .extracting(RegisteredOAuthClient::clientId).isEqualTo("portable-dcr-winner");\n            assertThat(oauthStore.deleteRegisteredClient(gatewayId, portableIssuer)).isTrue();\n\n            String audienceHash = "e".repeat(64);\n'''
if old not in text:
    raise SystemExit('JdbcCrossDatabaseIntegrationTest DCR lease insertion point changed')
cross_path.write_text(text.replace(old, new, 1))

print('implemented OAuth DCR lease-expiry publication fencing')
