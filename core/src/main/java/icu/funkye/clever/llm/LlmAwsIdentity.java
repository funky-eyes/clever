package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheLlmTransport;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;

/** A selected source stays fixed for the lifetime of a native S3 worker. Never fall through on failure. */
final class LlmAwsIdentity implements AutoCloseable {
    private static final String ROLE_PATH = "/latest/meta-data/iam/security-credentials/";
    private static final String POD_IDENTITY = "http://169.254.170.23/v1/credentials";
    private static final Set<String> UNSUPPORTED = Set.of(
            "AWS_ENDPOINT_URL",
            "AWS_ENDPOINT_URL_S3",
            "AWS_ENDPOINT_URL_STS",
            "AWS_EC2_METADATA_SERVICE_ENDPOINT",
            "AWS_CONTAINER_AUTHORIZATION_TOKEN",
            "AWS_SHARED_CREDENTIALS_FILE",
            "AWS_CONFIG_FILE",
            "AWS_PROFILE");
    private final Source source;
    private final LlmCloudIdentity metadata = new LlmCloudIdentity();
    private Keys current;

    record Keys(String id, String secret, String session, Instant expires) {
        Keys {
            if (!id.matches("[A-Z0-9]{16,128}")
                    || !secret.matches("[A-Za-z0-9/+=]{40}")
                    || session != null && !session.matches("[A-Za-z0-9/+_.=-]{1,4096}")) throw invalid();
        }

        @Override
        public String toString() {
            return "Amazon S3 usage credential";
        }
    }

    @FunctionalInterface
    private interface Source {
        Keys read(LlmCloudIdentity metadata, long deadline) throws IOException, InterruptedException;
    }

    private LlmAwsIdentity(Source source) {
        this.source = source;
    }

    static LlmAwsIdentity fixed(String key, String secret, String session) {
        var keys = new Keys(key, secret, session, Instant.MAX);
        return new LlmAwsIdentity((metadata, deadline) -> keys);
    }

    static LlmAwsIdentity cloud(Map<String, String> settings, ApacheLlmTransport http, String region, URI fixture) {
        if (UNSUPPORTED.stream().anyMatch(settings::containsKey)) throw invalid();
        if (settings.containsKey("AWS_ACCESS_KEY_ID")
                || settings.containsKey("AWS_SECRET_ACCESS_KEY")
                || settings.containsKey("AWS_SESSION_TOKEN")) {
            return fixed(
                    settings.getOrDefault("AWS_ACCESS_KEY_ID", ""),
                    settings.getOrDefault("AWS_SECRET_ACCESS_KEY", ""),
                    settings.get("AWS_SESSION_TOKEN"));
        }
        if (settings.containsKey("AWS_ROLE_ARN")
                || settings.containsKey("AWS_WEB_IDENTITY_TOKEN_FILE")
                || settings.containsKey("AWS_ROLE_SESSION_NAME")) {
            String role = settings.getOrDefault("AWS_ROLE_ARN", "");
            String name = settings.getOrDefault("AWS_ROLE_SESSION_NAME", "clever-usage");
            Path file = tokenFile(settings.getOrDefault("AWS_WEB_IDENTITY_TOKEN_FILE", ""));
            if (role.length() > 2048
                    || !role.matches("arn:aws:iam::[0-9]{12}:role/[A-Za-z0-9_+=,.@/-]++")
                    || !name.matches("[A-Za-z0-9_+=,.@-]{2,64}")) throw invalid();
            var endpoint =
                    fixture == null ? URI.create("https://sts." + region + ".amazonaws.com/") : fixture.resolve("/");
            return new LlmAwsIdentity(
                    (metadata, deadline) -> LlmAwsSts.assume(http, endpoint, role, name, projected(file), deadline));
        }
        String relative = settings.get("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
        if (relative != null) {
            if (!relative.matches("/v2/credentials/[A-Za-z0-9_-]{1,128}")
                    || settings.containsKey("AWS_CONTAINER_CREDENTIALS_FULL_URI")
                    || settings.containsKey("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE")) throw invalid();
            URI endpoint = (fixture == null ? URI.create("http://169.254.170.2") : fixture).resolve(relative);
            return new LlmAwsIdentity((metadata, deadline) ->
                    json(metadata, HttpRequest.newBuilder(endpoint).build(), deadline, false));
        }
        if (settings.containsKey("AWS_CONTAINER_CREDENTIALS_FULL_URI")
                || settings.containsKey("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE")) {
            if (!POD_IDENTITY.equals(settings.get("AWS_CONTAINER_CREDENTIALS_FULL_URI"))) throw invalid();
            Path file = tokenFile(settings.getOrDefault("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", ""));
            URI endpoint = fixture == null ? URI.create(POD_IDENTITY) : fixture.resolve("/v1/credentials");
            return new LlmAwsIdentity((metadata, deadline) -> json(
                    metadata,
                    HttpRequest.newBuilder(endpoint)
                            .header("Authorization", projected(file))
                            .build(),
                    deadline,
                    false));
        }
        if (!"false".equalsIgnoreCase(settings.getOrDefault("AWS_EC2_METADATA_DISABLED", "false"))) throw invalid();
        URI origin = fixture == null ? URI.create("http://169.254.169.254") : fixture;
        return new LlmAwsIdentity((metadata, deadline) -> instance(metadata, origin, deadline));
    }

    Keys credentials(long deadline) throws IOException, InterruptedException {
        LlmCloudIdentity.remaining(deadline);
        if (current == null || !current.expires().isAfter(Instant.now().plusSeconds(30)))
            current = source.read(metadata, deadline);
        return current;
    }

    void invalidate() {
        current = null;
    }

    @Override
    public void close() {
        invalidate();
        metadata.close();
    }

    private static Keys instance(LlmCloudIdentity metadata, URI origin, long deadline)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(origin.resolve("/latest/api/token"))
                .header("X-aws-ec2-metadata-token-ttl-seconds", "60")
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build();
        String token = new String(read(metadata, request, deadline), StandardCharsets.US_ASCII);
        if (!token.matches("[!-~]{1,4096}")) throw unavailable();
        String header = "X-aws-ec2-metadata-token";
        var roles = HttpRequest.newBuilder(origin.resolve(ROLE_PATH))
                .header(header, token)
                .build();
        String role = new String(read(metadata, roles, deadline), StandardCharsets.US_ASCII).stripTrailing();
        if (!role.matches("[A-Za-z0-9_+=,.@-]{1,64}") || role.equals(".") || role.equals("..")) throw unavailable();
        return json(
                metadata,
                HttpRequest.newBuilder(origin.resolve(ROLE_PATH + role))
                        .header(header, token)
                        .build(),
                deadline,
                true);
    }

    private static byte[] read(LlmCloudIdentity metadata, HttpRequest request, long deadline)
            throws IOException, InterruptedException {
        var response = metadata.metadata(request, deadline);
        if (response.statusCode() != 200) throw unavailable();
        return response.body();
    }

    private static Keys json(LlmCloudIdentity metadata, HttpRequest request, long deadline, boolean instance)
            throws IOException, InterruptedException {
        var body = OpenAiChatJson.object(read(metadata, request, deadline));
        if (body == null
                || body.hasNonNull("Error")
                || body.hasNonNull("error")
                || (instance || body.has("Code"))
                        && !"Success".equals(body.path("Code").stringValue(null))) throw unavailable();
        return temporary(
                body.path("AccessKeyId").stringValue(null),
                body.path("SecretAccessKey").stringValue(null),
                body.path("Token").stringValue(null),
                body.path("Expiration").stringValue(null));
    }

    static Keys temporary(String id, String secret, String token, String expiration) throws IOException {
        if (id == null || secret == null || token == null || expiration == null) throw unavailable();
        try {
            var expires = Instant.parse(expiration);
            var now = Instant.now();
            if (!expires.isAfter(now) || expires.isAfter(now.plusSeconds(86400))) throw unavailable();
            return new Keys(id, secret, token, expires);
        } catch (IllegalArgumentException | DateTimeParseException rejected) {
            throw unavailable();
        }
    }

    private static Path tokenFile(String name) {
        try {
            var path = Path.of(name);
            if (path.isAbsolute()) return path;
        } catch (IllegalArgumentException ignored) {
            // Never retain parser diagnostics containing an operator path.
        }
        throw invalid();
    }

    private static String projected(Path file) throws IOException {
        // Kubernetes rotates mounted tokens using symlinks. Resolve the file anew on each refresh.
        if (!Files.isRegularFile(file)) throw unavailable();
        try (var stream = Files.newInputStream(file)) {
            String token = new String(stream.readNBytes(20003), StandardCharsets.US_ASCII);
            if (token.endsWith("\n")) token = token.substring(0, token.length() - 1);
            if (token.length() <= 20000 && token.matches("[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]++"))
                return token;
        } catch (IOException ignored) {
            // Never include a secret path in diagnostics.
        }
        throw unavailable();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Amazon S3 usage credential");
    }

    static IOException unavailable() {
        return new IOException("Amazon S3 usage identity unavailable");
    }
}
