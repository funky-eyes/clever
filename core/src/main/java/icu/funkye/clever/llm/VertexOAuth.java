package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Google service-account JWT exchange over the application-owned Apache transport. */
final class VertexOAuth {
    private final ReentrantLock lock = new ReentrantLock();

    private static final URI GOOGLE_TOKEN_URI = URI.create("https://oauth2.googleapis.com/token");
    private static final String SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final String GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    private static final int MAX_CREDENTIAL = 8192;
    private static final int MAX_TOKEN_RESPONSE = 32768;
    private static final long MAX_TOKEN_SECONDS = 3600;
    private static final long REFRESH_MARGIN_SECONDS = 30;
    private static final int MAX_CACHE = 128;
    private static final Pattern ACCOUNT =
            Pattern.compile("[a-zA-Z0-9._+-]{1,128}@[a-zA-Z0-9.-]{1,160}\\.gserviceaccount\\.com");
    private static final Pattern KEY_ID = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9._~+/-]++=*+");
    private static final Set<String> FIELDS = Set.of(
            "type",
            "project_id",
            "private_key_id",
            "private_key",
            "client_email",
            "client_id",
            "auth_uri",
            "token_uri",
            "auth_provider_x509_cert_url",
            "client_x509_cert_url",
            "universe_domain");
    private static final String PEM_START = "-----BEGIN PRIVATE KEY-----\n";
    private static final String PEM_END = "\n-----END PRIVATE KEY-----";
    private final LinkedHashMap<CacheKey, Token> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Semaphore exchanging = new Semaphore(16);

    record Credential(String email, RSAPrivateKey key, String keyId, URI uri) {
        @Override
        public String toString() {
            return "Vertex service-account credential";
        }
    }

    private record CacheKey(String team, String provider, URI base, String digest) {}

    private record Token(String value, long validUntil, long refreshAt) {
        @Override
        public String toString() {
            return "Vertex OAuth token";
        }
    }

    static Credential parse(String raw) {
        if (raw == null || raw.length() > MAX_CREDENTIAL) throw invalid();
        var body = OpenAiChatJson.object(raw.getBytes(StandardCharsets.UTF_8));
        if (body == null || !FIELDS.containsAll(body.propertyNames())) throw invalid();
        for (String name : body.propertyNames()) {
            if (!body.get(name).isTextual() || body.get(name).textValue().isBlank()) throw invalid();
        }
        if (body.has("type") && !"service_account".equals(body.get("type").textValue())
                || body.has("universe_domain")
                        && !"googleapis.com".equals(body.get("universe_domain").textValue())) throw invalid();
        String email = body.path("client_email").asText("");
        String keyId = body.path("private_key_id").asText(null);
        if (!ACCOUNT.matcher(email).matches()
                || keyId != null && !KEY_ID.matcher(keyId).matches()) throw invalid();
        URI uri = GOOGLE_TOKEN_URI;
        if (body.has("token_uri")) {
            try {
                uri = URI.create(body.get("token_uri").textValue());
            } catch (IllegalArgumentException ignored) {
                throw invalid();
            }
            if (!GOOGLE_TOKEN_URI.equals(uri) && !validFixture(uri)) throw invalid();
        }
        return new Credential(email, readKey(body.path("private_key").asText("")), keyId, uri);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Vertex service-account credential");
    }

    private static RSAPrivateKey readKey(String value) {
        String pem = value.replace("\r\n", "\n").strip();
        if (!pem.startsWith(PEM_START) || !pem.endsWith(PEM_END)) throw invalid();
        String encoded = pem.substring(PEM_START.length(), pem.length() - PEM_END.length())
                .replace("\n", "");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException ignored) {
            throw invalid();
        }
        try {
            var key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(bytes));
            if (!(key instanceof RSAPrivateKey rsa)
                    || rsa.getModulus().bitLength() < 2048
                    || rsa.getModulus().bitLength() > 4096) throw invalid();
            return rsa;
        } catch (GeneralSecurityException ignored) {
            throw invalid();
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static boolean validFixture(URI uri) {
        return "http".equals(uri.getScheme())
                && VertexLlm.loopback(uri)
                && uri.getPort() > 0
                && uri.getPort() <= 65535
                && "/token".equals(uri.getRawPath())
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
    }

    static void validateDestination(URI base, URI token) {
        if (VertexLlm.loopback(base)) {
            if (!validFixture(token) || !base.getHost().equals(token.getHost()) || base.getPort() != token.getPort())
                throw invalid();
        } else if (!GOOGLE_TOKEN_URI.equals(token)) throw invalid();
    }

    String authorize(
            ApacheLlmTransport http,
            LlmRegistry.Model model,
            URI base,
            String raw,
            long deadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        var key = new CacheKey(model.teamId(), model.providerId(), base, digest(raw));
        var token = cached(key);
        if (token != null) return active(token, deadline, abort);
        if (!exchanging.tryAcquire()) throw Failure.provider();
        try {
            token = cached(key);
            if (token != null) return active(token, deadline, abort);
            var credential = parse(raw);
            validateDestination(base, credential.uri());
            recheck.run();
            token = exchange(http, credential, SCOPE, deadline, abort);
            recheck.run();
            String access = active(token, deadline, abort);
            remember(key, token);
            return access;
        } finally {
            exchanging.release();
        }
    }

    /** Each storage worker owns one fixed credential and never uses the inference cache. */
    static final class StorageAccess implements AutoCloseable {
        private final Credential credential;
        private final URI metadata;
        private final LlmCloudIdentity identity = new LlmCloudIdentity();
        private Token current;

        StorageAccess(URI base) {
            credential = null;
            URI origin = VertexLlm.loopback(base) ? base : URI.create("http://169.254.169.254");
            metadata = origin.resolve("/computeMetadata/v1/instance/service-accounts/default/token");
        }

        StorageAccess(String raw, URI base) {
            metadata = null;
            try {
                credential = parse(raw);
                validateDestination(base, credential.uri());
            } catch (IllegalArgumentException ignored) {
                throw new IllegalArgumentException("Invalid GCS service-account credential");
            }
        }

        String authorize(ApacheLlmTransport http, long deadline) throws IOException, InterruptedException {
            if (current == null || current.refreshAt() - System.nanoTime() <= 0)
                current = metadata != null
                        ? metadataToken(deadline)
                        : exchange(
                                http,
                                credential,
                                "https://www.googleapis.com/auth/devstorage.read_write",
                                deadline,
                                RequestAbortSignal.NONE);
            return active(current, deadline, RequestAbortSignal.NONE);
        }

        void invalidate() {
            current = null;
        }

        private Token metadataToken(long deadline) throws IOException, InterruptedException {
            var request = HttpRequest.newBuilder(metadata)
                    .header("Metadata-Flavor", "Google")
                    .GET()
                    .build();
            var response = identity.metadata(request, deadline);
            if (!response.headers().allValues("Metadata-Flavor").equals(java.util.List.of("Google")))
                throw Failure.provider();
            return token(response);
        }

        @Override
        public void close() {
            invalidate();
            identity.close();
        }
    }

    private static Token exchange(
            ApacheLlmTransport http, Credential credential, String scope, long deadline, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        String jwt = assertion(credential, scope);
        String form = "grant_type=" + URLEncoder.encode(GRANT, StandardCharsets.UTF_8) + "&assertion="
                + URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        var request = new ApacheLlmTransport.Request(
                credential.uri(),
                Map.of("Accept", "application/json"),
                form.getBytes(StandardCharsets.US_ASCII),
                ContentType.APPLICATION_FORM_URLENCODED);
        return token(http.send(request, remaining(deadline, abort), MAX_TOKEN_RESPONSE, abort));
    }

    private static String active(Token token, long deadline, RequestAbortSignal abort) throws IOException {
        remaining(deadline, abort);
        if (token.validUntil() - System.nanoTime() <= 0) throw Failure.provider();
        return token.value();
    }

    private Token cached(CacheKey key) {
        lock.lock();
        try {
            var token = cache.get(key);
            if (token == null || token.refreshAt() - System.nanoTime() > 0) return token;
            cache.remove(key);
            return null;
        } finally {
            lock.unlock();
        }
    }

    private void remember(CacheKey key, Token token) {
        lock.lock();
        try {
            if (token.refreshAt() - System.nanoTime() <= 0) return;
            cache.put(key, token);
            if (cache.size() > MAX_CACHE) cache.pollFirstEntry();
        } finally {
            lock.unlock();
        }
    }

    private static Token token(ApacheLlmTransport.Response response) {
        var types = response.headers().allValues("content-type");
        if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw Failure.provider();
        var body = OpenAiChatJson.object(response.body());
        if (body == null
                || body.hasNonNull("error")
                || !"Bearer".equalsIgnoreCase(body.path("token_type").asText(null))
                || !OpenAiChatJson.whole(body.path("expires_in"))) throw Failure.provider();
        long seconds = body.get("expires_in").longValue();
        var value = body.path("access_token");
        if (!value.isTextual()
                || value.textValue().length() > 8192
                || !TOKEN.matcher(value.textValue()).matches()
                || seconds <= 0
                || seconds > MAX_TOKEN_SECONDS) throw Failure.provider();
        long now = System.nanoTime();
        return new Token(
                value.textValue(),
                now + TimeUnit.SECONDS.toNanos(seconds),
                now + TimeUnit.SECONDS.toNanos(seconds - REFRESH_MARGIN_SECONDS));
    }

    private static String assertion(Credential credential, String scope) {
        long issued = Instant.now().getEpochSecond();
        var header = JSON.createObjectNode().put("alg", "RS256").put("typ", "JWT");
        if (credential.keyId() != null) header.put("kid", credential.keyId());
        var claims = JSON.createObjectNode()
                .put("iss", credential.email())
                .put("scope", scope)
                .put("aud", credential.uri().toString())
                .put("iat", issued)
                .put("exp", issued + MAX_TOKEN_SECONDS);
        String input = base64(JSON.writeValueAsBytes(header)) + "." + base64(JSON.writeValueAsBytes(claims));
        try {
            var signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(credential.key());
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + base64(signer.sign());
        } catch (GeneralSecurityException ignored) {
            throw Failure.provider();
        }
    }

    private static String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String digest(String raw) {
        try {
            return base64(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ignored) {
            throw Failure.provider();
        }
    }

    private static Duration remaining(long deadline, RequestAbortSignal abort) throws IOException {
        if (abort.isAborted()) throw new IOException("Provider request cancelled");
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new HttpTimeoutException("Provider request timed out");
        return Duration.ofNanos(remaining);
    }
}
