from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java')
text = path.read_text()
old = '''import icu.funkye.clever.security.JdbcSecretReencryptionService;\nimport icu.funkye.clever.security.SecretCipher;\n'''
new = '''import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\nimport icu.funkye.clever.security.JdbcSecretReencryptionService;\nimport icu.funkye.clever.security.SecretCipher;\n'''
if old not in text:
    raise SystemExit('real-db import insertion point changed')
text = text.replace(old, new, 1)
old = '''            try (PreparedStatement verify = connection.prepareStatement(\n                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {\n                verify.setString(1, gatewayId);\n                verify.setString(2, userId);\n                try (ResultSet rs = verify.executeQuery()) {\n                    assertThat(rs.next()).isTrue();\n                    String encoded = rs.getString(1);\n                    assertThat(encoded).startsWith(secretCipher.currentEnvelopePrefix());\n                    assertThat(secretCipher.decrypt(encoded)).isEqualTo("portable-access-secret");\n                }\n            }\n'''
new = '''            try (PreparedStatement verify = connection.prepareStatement(\n                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {\n                verify.setString(1, gatewayId);\n                verify.setString(2, userId);\n                try (ResultSet rs = verify.executeQuery()) {\n                    assertThat(rs.next()).isTrue();\n                    String encoded = rs.getString(1);\n                    assertThat(encoded).startsWith(secretCipher.currentEnvelopePrefix());\n                    assertThat(secretCipher.decrypt(encoded)).isEqualTo("portable-access-secret");\n                }\n            }\n\n            // SELECT ... FOR UPDATE + decrypt/compare/delete must be portable on both acceptance databases.\n            JdbcGatewayOAuthStore oauthStore = new JdbcGatewayOAuthStore(dataSource, secretCipher);\n            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "stale-portable-access")).isFalse();\n            assertThat(oauthStore.findToken(gatewayId, userId)).get()\n                    .extracting(icu.funkye.clever.oauth.GatewayOAuthToken::accessToken)\n                    .isEqualTo("portable-access-secret");\n            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "portable-access-secret")).isTrue();\n            assertThat(oauthStore.findToken(gatewayId, userId)).isEmpty();\n'''
if old not in text:
    raise SystemExit('real-db OAuth fencing insertion point changed')
path.write_text(text.replace(old, new, 1))
print('added MySQL/PostgreSQL stale-401 compare-delete coverage')
