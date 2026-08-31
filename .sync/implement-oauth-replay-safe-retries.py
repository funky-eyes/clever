from pathlib import Path

ROOT = Path('.')
client_path = ROOT / 'core/src/main/java/icu/funkye/clever/upstream/OAuthTokenEndpointClient.java'
s = client_path.read_text()
old_comment = ''' * fields; this transport owns the common security boundary: token URL validation, client authentication, redirects,\n * bounded retries and bounded response parsing.</p>\n'''
new_comment = ''' * fields; this transport owns the common security boundary: token URL validation, client authentication, redirects,\n * replay-safe bounded retries and bounded response parsing. Only client_credentials is automatically replayed;\n * authorization codes, refresh tokens and token-exchange credentials are never re-sent after an ambiguous attempt.</p>\n'''
if old_comment not in s:
    raise SystemExit('OAuthTokenEndpointClient class comment changed')
s = s.replace(old_comment, new_comment, 1)
old_loop = '''        Response last = null;\n        for (int attempt = 0; attempt <= maxRetries; attempt++) {\n'''
new_loop = '''        // Authorization codes and rotating refresh tokens are one-time credentials. A request may have been\n        // consumed by the AS even when Clever observes an IOException/429/5xx; replaying it can turn an ambiguous\n        // success into invalid_grant or trigger refresh-token reuse detection. Keep automatic retries exclusively\n        // for client_credentials, whose client authentication is not consumed by the request. Token exchange is\n        // conservatively single-attempt because deployments may impose one-time subject-token semantics.\n        int allowedRetries = replaySafe(baseFields) ? maxRetries : 0;\n        Response last = null;\n        for (int attempt = 0; attempt <= allowedRetries; attempt++) {\n'''
if old_loop not in s:
    raise SystemExit('OAuthTokenEndpointClient retry loop changed')
s = s.replace(old_loop, new_loop, 1)
s = s.replace('''                if (attempt == maxRetries) throw transientFailure;\n''', '''                if (attempt == allowedRetries) throw transientFailure;\n''', 1)
s = s.replace('''            if (!retryable(response.statusCode()) || attempt == maxRetries) break;\n''', '''            if (!retryable(response.statusCode()) || attempt == allowedRetries) break;\n''', 1)
marker = '''    private static boolean retryable(int status) { return status == 429 || (status >= 500 && status <= 599); }\n\n'''
helper = '''    private static boolean replaySafe(List<FormField> fields) {\n        if (fields == null) return false;\n        String grantType = null;\n        for (FormField field : fields) {\n            if (!"grant_type".equals(field.name())) continue;\n            if (grantType != null && !grantType.equals(field.value())) return false;\n            grantType = field.value();\n        }\n        return "client_credentials".equals(grantType);\n    }\n\n'''
if marker not in s:
    raise SystemExit('OAuthTokenEndpointClient retry helper point changed')
s = s.replace(marker, helper + marker, 1)
client_path.write_text(s)

# Add explicit regression tests for every one-time/ambiguous grant class.
test_path = ROOT / 'core/src/test/java/icu/funkye/clever/upstream/OAuthTokenEndpointClientTest.java'
t = test_path.read_text()
insert_at = '''    @Test\n    void malformedNonSuccessBodyPreservesHttpStatus() throws Exception {\n'''
new_tests = r'''    @Test
    void neverReplaysAuthorizationCodeOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("authorization_code");
    }

    @Test
    void neverReplaysRefreshTokenOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("refresh_token");
    }

    @Test
    void conservativelyNeverReplaysTokenExchangeOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("urn:ietf:params:oauth:grant-type:token-exchange");
    }

'''
if insert_at not in t:
    raise SystemExit('OAuthTokenEndpointClientTest insertion point changed')
t = t.replace(insert_at, new_tests + insert_at, 1)
helper_at = '''    private static OAuthTokenEndpointClient client(int retries) {\n'''
helper_test = r'''    private static void assertGrantIsSingleAttempt(String grantType) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":\"temporarily_unavailable\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            var response = client(3).request(config,
                    List.of(new OAuthTokenEndpointClient.FormField("grant_type", grantType)));
            assertThat(response.status()).isEqualTo(503);
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

'''
if helper_at not in t:
    raise SystemExit('OAuthTokenEndpointClientTest helper point changed')
t = t.replace(helper_at, helper_test + helper_at, 1)
test_path.write_text(t)

# Keep the real-DB negative fence test log secret-minimized: the CHECK only needs a v1 prefix sentinel.
cross_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
cross = cross_path.read_text()
old = '''                blockedLegacyWrite.setString(1, legacyV1(encryptionKey, "must-be-blocked"));\n'''
new = '''                blockedLegacyWrite.setString(1, "v1:blocked-sentinel");\n'''
if old not in cross:
    raise SystemExit('real-db blocked legacy-write fixture changed')
cross_path.write_text(cross.replace(old, new, 1))

print('implemented grant-aware replay-safe OAuth retries and secret-minimized fence negative fixture')
