from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java')
text = path.read_text()
old = '''import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\n'''
new = '''import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;\nimport icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\n'''
if old not in text:
    raise SystemExit('real-db exchange import insertion point changed')
text = text.replace(old, new, 1)
old = '''            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "portable-access-secret")).isTrue();\n            assertThat(oauthStore.findToken(gatewayId, userId)).isEmpty();\n'''
new = '''            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "portable-access-secret")).isTrue();\n            assertThat(oauthStore.findToken(gatewayId, userId)).isEmpty();\n\n            String audienceHash = "e".repeat(64);\n            String exchangeKeyHash = "f".repeat(64);\n            assertThat(oauthStore.tryAcquireExchangeLease(\n                    gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchange-lease", 1000, 1060)).isTrue();\n            GatewayOAuthExchangeToken exchanged = new GatewayOAuthExchangeToken(\n                    gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchanged-access",\n                    1300, 1000, 1000);\n            assertThat(oauthStore.saveExchangeTokenIfLease(exchanged, "portable-exchange-lease")).isTrue();\n            assertThat(oauthStore.deleteExchangeTokenIfAccessToken(\n                    gatewayId, userId, audienceHash, exchangeKeyHash, "stale-exchanged-access")).isFalse();\n            assertThat(oauthStore.findExchangeToken(gatewayId, userId, audienceHash, exchangeKeyHash)).get()\n                    .extracting(GatewayOAuthExchangeToken::accessToken).isEqualTo("portable-exchanged-access");\n            assertThat(oauthStore.deleteExchangeTokenIfAccessToken(\n                    gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchanged-access")).isTrue();\n            assertThat(oauthStore.findExchangeToken(gatewayId, userId, audienceHash, exchangeKeyHash)).isEmpty();\n'''
if old not in text:
    raise SystemExit('real-db exact exchange invalidation insertion point changed')
path.write_text(text.replace(old, new, 1))
print('added MySQL/PostgreSQL exact token-exchange 401 compare-delete coverage')
