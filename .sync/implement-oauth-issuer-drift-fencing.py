from pathlib import Path

ROOT = Path('.')

provider_path = ROOT / 'core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java'
text = provider_path.read_text()
old = '''        GatewayOAuthToken current = store.findToken(gateway.id(), userId).orElse(null);\n        if (current == null) throw authorizationRequired(gateway);\n        if (!sameIssuer(expectedIssuer, current.issuer())) {\n            store.deleteToken(gateway.id(), userId);\n            throw authorizationRequired(gateway);\n        }\n        config = clientResolver.resolve(gateway, config, false);\n'''
new = '''        GatewayOAuthToken current = store.findToken(gateway.id(), userId).orElse(null);\n        if (current == null) throw authorizationRequired(gateway);\n        if (!sameIssuer(expectedIssuer, current.issuer())) {\n            // Fence the invalidation to the exact stale credential we inspected. A concurrent authorization\n            // callback may publish a correctly issuer-bound successor between this read and deletion.\n            if (store.deleteTokenIfAccessToken(gateway.id(), userId, current.accessToken())) {\n                throw authorizationRequired(gateway);\n            }\n            GatewayOAuthToken replacement = usableCurrentToken(gateway.id(), userId, expectedIssuer);\n            if (replacement != null) return replacement.accessToken();\n            throw new McpServiceException(-32001,\n                    "OAuth credential changed while issuer validation was in progress; retry the request");\n        }\n        config = clientResolver.resolve(gateway, config, false);\n'''
if old not in text:
    raise SystemExit('authorizationCodeToken issuer mismatch block changed')
provider_path.write_text(text.replace(old, new, 1))

test_path = ROOT / 'core/src/test/java/icu/funkye/clever/upstream/GatewayOAuthTokenProviderTest.java'
text = test_path.read_text()
needle = '''    @Test\n    void protectedResourceChallengeInvalidatesRejectedAuthorizationCodeToken() throws Exception {\n'''
test = '''    @Test\n    void staleIssuerMismatchCannotDeleteConcurrentCorrectlyBoundAuthorization() throws Exception {\n        ObjectNode oauth = JSON.createObjectNode();\n        oauth.put("grant_type", "authorization_code");\n        oauth.put("issuer", "https://issuer-a.example");\n        GatewayRecord gateway = gateway("https://resource.example/mcp", oauth);\n        InMemoryOAuthStore store = new InMemoryOAuthStore();\n        long now = Instant.now().getEpochSecond();\n        GatewayOAuthToken stale = new GatewayOAuthToken(\n                "g1", "user-1", "https://issuer-b.example", "wrong-as-token", null,\n                "Bearer", now + 3600, List.of("mcp:read"), now, now);\n        GatewayOAuthToken replacement = new GatewayOAuthToken(\n                "g1", "user-1", "https://issuer-a.example", "correct-as-token", "correct-refresh",\n                "Bearer", now + 3600, List.of("mcp:read"), now, now + 1);\n        store.saveToken(stale);\n        store.beforeDeleteTokenIfAccessToken(() -> store.saveToken(replacement));\n        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);\n        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);\n\n        assertThat(provider.accessToken(gateway, user)).isEqualTo("correct-as-token");\n        assertThat(store.findToken("g1", "user-1")).get()\n                .usingRecursiveComparison().isEqualTo(replacement);\n    }\n\n    @Test\n    void protectedResourceChallengeInvalidatesRejectedAuthorizationCodeToken() throws Exception {\n'''
if needle not in text:
    raise SystemExit('issuer drift regression insertion point changed')
text = text.replace(needle, test, 1)

old = '''        private final Map<String, GatewayOAuthExchangeToken> exchangeTokens = new ConcurrentHashMap<>();\n        private final Map<String, RefreshLease> exchangeLeases = new ConcurrentHashMap<>();\n\n        @Override public boolean available() { return true; }\n'''
new = '''        private final Map<String, GatewayOAuthExchangeToken> exchangeTokens = new ConcurrentHashMap<>();\n        private final Map<String, RefreshLease> exchangeLeases = new ConcurrentHashMap<>();\n        private Runnable beforeDeleteTokenIfAccessToken;\n\n        void beforeDeleteTokenIfAccessToken(Runnable hook) {\n            beforeDeleteTokenIfAccessToken = hook;\n        }\n\n        @Override public boolean available() { return true; }\n'''
if old not in text:
    raise SystemExit('InMemoryOAuthStore hook field insertion point changed')
text = text.replace(old, new, 1)

old = '''        @Override public synchronized boolean deleteTokenIfAccessToken(\n                String gatewayId, String userId, String rejectedAccessToken) {\n            String key = key(gatewayId, userId);\n            GatewayOAuthToken current = tokens.get(key);\n'''
new = '''        @Override public synchronized boolean deleteTokenIfAccessToken(\n                String gatewayId, String userId, String rejectedAccessToken) {\n            Runnable hook = beforeDeleteTokenIfAccessToken;\n            beforeDeleteTokenIfAccessToken = null;\n            if (hook != null) hook.run();\n            String key = key(gatewayId, userId);\n            GatewayOAuthToken current = tokens.get(key);\n'''
if old not in text:
    raise SystemExit('InMemoryOAuthStore compare-delete hook insertion point changed')
text = text.replace(old, new, 1)
test_path.write_text(text)

print('implemented OAuth issuer-drift compare-delete fencing with deterministic race regression')
