package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(20)
class LlmAwsIdentityTest {
    private static final String KEY = "ASIAEXAMPLE123456789";
    private static final String SECRET = "s".repeat(40);
    private static final String ROLE = "arn:aws:iam::111122223333:role/team/usage-exporter";
    private static final String SESSION = "worker+test";
    private static final String TOKEN_PATH = "/latest/api/token";
    private static final String ROLE_PATH = "/latest/meta-data/iam/security-credentials/";
    private static final String ECS_PATH = "/v2/credentials/fixture-task-123";
    private static final String EKS = "http://169.254.170.23/v1/credentials";
    private static final String XMLNS = "https://sts.amazonaws.com/doc/2011-06-15/";
    private static final String IDENTITY = "projected.token.initial";
    private static final List<JdbcLlmUsageStore.SettledUsage> EVENTS = List.of(new JdbcLlmUsageStore.SettledUsage(
            "CHAT", "openai", "safe-model", false, false, 0, "SUCCESS", "reported", 19, 7L, 5L, 3L, null, null, null));

    @TempDir
    Path directory;

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    }

    private static Map<String, String> settings(String... entries) {
        var result = new HashMap<>(Map.of(
                "CLEVER_LLM_S3_REGION", "us-east-1",
                "CLEVER_LLM_S3_BUCKET", "example-bucket",
                "CLEVER_LLM_S3_AUTH_MODE", "cloud_identity"));
        for (int i = 0; i < entries.length; i += 2) result.put(entries[i], entries[i + 1]);
        return result;
    }

    @Test
    void implicitMetadataDoesNotOverrideExplicitEnvironmentCredentials() throws Exception {
        try (var fixture = new Fixture()) {
            for (boolean session : List.of(true, false)) {
                var env = settings(
                        "AWS_ACCESS_KEY_ID", KEY, "AWS_SECRET_ACCESS_KEY", SECRET, "AWS_EC2_METADATA_DISABLED", "true");
                if (session) env.put("AWS_SESSION_TOKEN", "env-token");
                try (var wire = fixture.wire(env)) {
                    var request = wire.request(EVENTS, deadline());
                    assertThat(request.headers().get("authorization"))
                            .contains(KEY + "/")
                            .doesNotContain(SECRET);
                    assertThat(request.headers().get("x-amz-security-token")).isEqualTo(session ? "env-token" : null);
                    assertThat(request.headers()).containsEntry("if-none-match", "*");
                    assertThat(request.target().getPath()).startsWith("/clever/llm-usage/");
                    wire.onUnauthorized();
                    assertThat(wire.request(EVENTS, deadline()).headers().get("authorization"))
                            .contains(KEY + "/");
                }
            }
            assertThat(fixture.calls).isEmpty();
            assertThatThrownBy(() ->
                            LlmS3UsageExporter.wire(settings(), fixture.http, URI.create("https://attacker.invalid")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("attacker");
        }
    }

    @Test
    void nativeSourceSelectionDefersAllProjectedTokenReadsUntilFirstDelivery() throws Exception {
        String absent = directory.resolve("not-mounted-yet").toString();
        for (var env : List.of(
                settings("AWS_ROLE_ARN", ROLE, "AWS_WEB_IDENTITY_TOKEN_FILE", absent),
                settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", ECS_PATH),
                settings(
                        "AWS_CONTAINER_CREDENTIALS_FULL_URI", EKS, "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", absent))) {
            try (var wire = LlmS3UsageExporter.wire(env, null, null)) {
                assertThat(wire).isNotNull();
                if (!env.containsKey("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI")) {
                    assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                            .isInstanceOf(IOException.class)
                            .hasMessageNotContaining(absent)
                            .hasNoCause();
                }
            }
        }
    }

    @Test
    void invalidSourcesFailClosedInsteadOfFallingThroughToAnotherIdentity() throws Exception {
        try (var fixture = new Fixture()) {
            for (var invalid : List.of(
                    settings("AWS_ACCESS_KEY_ID", KEY),
                    settings("AWS_SECRET_ACCESS_KEY", SECRET),
                    settings("AWS_SESSION_TOKEN", "fixture-private"),
                    settings("AWS_ROLE_ARN", ROLE),
                    settings("AWS_ROLE_SESSION_NAME", SESSION),
                    settings("AWS_WEB_IDENTITY_TOKEN_FILE", "/fixture-private"),
                    settings("AWS_WEB_IDENTITY_TOKEN_FILE", "/fixture-private", "AWS_ROLE_ARN", "invalid"),
                    settings("AWS_WEB_IDENTITY_TOKEN_FILE", "relative", "AWS_ROLE_ARN", ROLE),
                    settings(
                            "AWS_WEB_IDENTITY_TOKEN_FILE",
                            "/fixture-private",
                            "AWS_ROLE_ARN",
                            ROLE,
                            "AWS_ROLE_SESSION_NAME",
                            "invalid\nname"),
                    settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "//attacker.invalid/a"),
                    settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/v2/credentials/../secret"),
                    settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/v2/credentials/task?token=fixture-private"),
                    settings(
                            "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI",
                            ECS_PATH,
                            "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                            "/fixture-private"),
                    settings(
                            "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                            EKS,
                            "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI",
                            ECS_PATH),
                    settings("AWS_CONTAINER_CREDENTIALS_FULL_URI", EKS),
                    settings("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", "/fixture-private"),
                    settings(
                            "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                            "http://attacker.invalid/v1/credentials",
                            "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                            "/fixture-private"),
                    settings("AWS_EC2_METADATA_DISABLED", "true"),
                    settings("AWS_EC2_METADATA_DISABLED", "maybe"))) {
                assertThatThrownBy(() -> fixture.wire(invalid))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining(KEY)
                        .hasMessageNotContaining(SECRET)
                        .hasMessageNotContaining("fixture-private")
                        .hasMessageNotContaining("attacker");
            }
            for (String override : List.of(
                    "AWS_ENDPOINT_URL",
                    "AWS_ENDPOINT_URL_S3",
                    "AWS_ENDPOINT_URL_STS",
                    "AWS_EC2_METADATA_SERVICE_ENDPOINT",
                    "AWS_CONTAINER_AUTHORIZATION_TOKEN",
                    "AWS_SHARED_CREDENTIALS_FILE",
                    "AWS_CONFIG_FILE",
                    "AWS_PROFILE")) {
                assertThatThrownBy(() -> fixture.wire(settings(override, "fixture-private")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("fixture-private");
            }
            assertThat(fixture.calls).isEmpty();
        }
    }

    @Test
    void ec2UsesImdsv2OnlyAndTiesThreeCallsAndTheUploadToTheDeliveryBudget() throws Exception {
        try (var fixture = new Fixture();
                var wire = fixture.wire(settings())) {
            assertThat(fixture.calls).isEmpty();
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime())).isInstanceOf(HttpTimeoutException.class);
            assertThat(fixture.calls).isEmpty();
            var upload = wire.request(EVENTS, deadline());
            assertThat(fixture.calls)
                    .containsExactly("PUT " + TOKEN_PATH, "GET " + ROLE_PATH, "GET " + ROLE_PATH + "team-role");
            assertThat(fixture.tokens).containsExactly("ttl:60", "imdsv2-session", "imdsv2-session");
            assertThat(upload.headers()).containsEntry("x-amz-security-token", "temporary-1");
            assertThat(upload.headers().get("authorization"))
                    .contains(KEY, "/us-east-1/s3/aws4_request", "x-amz-security-token");
            assertThat(wire.request(EVENTS, deadline()).headers()).containsEntry("x-amz-security-token", "temporary-1");
            assertThat(fixture.calls).hasSize(3);
            wire.onUnauthorized();
            assertThat(wire.request(EVENTS, deadline()).headers()).containsEntry("x-amz-security-token", "temporary-2");
            assertThat(fixture.calls).hasSize(6);
            fixture.http.send(upload, Duration.ofSeconds(2), 512, RequestAbortSignal.NONE);
            assertThat(fixture.uploads.take())
                    .contains("safe-model", "\"usage_state\":\"reported\"")
                    .doesNotContain(KEY, SECRET, "imdsv2-session", "temporary");
        }
    }

    @Test
    void simulatedEcsTaskRoleFailuresDoNotReplayOrBlockSubsequentSettlements() throws Exception {
        try (var fixture = new Fixture();
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            var model = LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider");
            var wire = fixture.wire(settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", ECS_PATH));
            try (var worker =
                    LlmObjectUsageExporter.start("Amazon S3", fixture.http, usage, wire, metrics.s3Export())) {
                for (int status : List.of(401, 200, 403, 200)) {
                    fixture.uploadStatus = status;
                    String id = UUID.randomUUID().toString();
                    var key = new LlmUsageStore.Key(id, 1);
                    assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(5, 3, 1L, 8), 19, 7L))
                            .isTrue();
                    assertThat(fixture.uploads.poll(4, TimeUnit.SECONDS))
                            .contains("safe-model", "\"total_tokens\":8")
                            .doesNotContain(KEY, SECRET, "private", id, "temporary");
                }
            }
            assertThat(fixture.unsigned.get()).isZero();
            assertThat(fixture.tokens).containsExactly("absent", "absent");
            assertThat(fixture.signed).containsExactly("temporary-1", "temporary-2", "temporary-2", "temporary-2");
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 2",
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 2")
                    .doesNotContain(KEY, SECRET, "private-caller", "temporary-1");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"eks", "irsa"})
    void refreshRereadsOnlyBoundedProjectedTokensAndNeverPutsThemInUploadHeadersOrUrls(String mode) throws Exception {
        Path tokenFile = Files.writeString(directory.resolve("token"), IDENTITY + "\n");
        boolean irsa = mode.equals("irsa");
        var env = irsa
                ? settings(
                        "AWS_ROLE_ARN",
                        ROLE,
                        "AWS_ROLE_SESSION_NAME",
                        SESSION,
                        "AWS_WEB_IDENTITY_TOKEN_FILE",
                        tokenFile.toString())
                : settings(
                        "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                        EKS,
                        "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                        tokenFile.toString());
        try (var fixture = new Fixture();
                var wire = fixture.wire(env)) {
            for (String token : List.of(IDENTITY, "projected.token.rotated")) {
                Files.writeString(tokenFile, token + "\n");
                var upload = wire.request(EVENTS, deadline());
                assertThat(upload.headers().toString()).doesNotContain(token, SECRET);
                assertThat(upload.target().toString()).doesNotContain(token, SECRET);
                assertThat(upload.headers().get("x-amz-security-token")).startsWith("temporary-");
                wire.onUnauthorized();
            }
            if (irsa) {
                assertThat(fixture.calls).containsExactly("POST /", "POST /");
                assertThat(fixture.forms).hasSize(2);
                for (var form : fixture.forms)
                    assertThat(form)
                            .contains(
                                    "Action=AssumeRoleWithWebIdentity",
                                    "Version=2011-06-15",
                                    "RoleArn=" + ROLE,
                                    "RoleSessionName=" + SESSION);
                assertThat(fixture.forms.poll()).contains("WebIdentityToken=" + IDENTITY);
                assertThat(fixture.forms.poll()).contains("WebIdentityToken=projected.token.rotated");
                assertThat(fixture.tokens).containsExactly("absent", "absent");
            } else {
                assertThat(fixture.calls).containsExactly("GET /v1/credentials", "GET /v1/credentials");
                assertThat(fixture.tokens).containsExactly(IDENTITY, "projected.token.rotated");
            }
            for (String invalid : List.of(
                    "", "fixture-private", "projected.token.invalid\r\nX-Extra: bad", "a.b." + "Z".repeat(20000))) {
                Files.writeString(tokenFile, invalid);
                assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                        .isInstanceOf(IOException.class)
                        .hasMessageNotContaining("fixture-private")
                        .hasMessageNotContaining(tokenFile.toString())
                        .hasNoCause();
            }
            Files.delete(tokenFile);
            assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                    .isInstanceOf(IOException.class)
                    .hasNoCause();
            assertThat(fixture.calls).hasSize(2);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "badToken",
                "badRole",
                "dotRole",
                "parentRole",
                "multipleRoles",
                "error",
                "disabled",
                "invalid",
                "missing",
                "missingSecret",
                "missingExpiration",
                "duplicate",
                "expired",
                "farFuture",
                "wrongKey",
                "illegalSession",
                "malformed",
                "oversize",
                "redirect",
                "badDate",
                "lowerMixed",
                "mixed"
            })
    void rejectsMalformedImdsv2WithoutV1FallbackOrUnsignedUpload(String fault) throws Exception {
        try (var fixture = new Fixture();
                var wire = fixture.wire(settings())) {
            fixture.fault = fault;
            assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                    .isInstanceOf(IOException.class)
                    .hasMessageNotContaining(KEY)
                    .hasMessageNotContaining(SECRET)
                    .hasMessageNotContaining("fixture-private");
            assertThat(fixture.calls).hasSizeLessThanOrEqualTo(3).doesNotContain("GET /other");
            assertThat(fixture.uploads).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "badRoot",
                "namespace",
                "outside",
                "xmlDuplicate",
                "duplicateSection",
                "nested",
                "expired",
                "malformed",
                "xmlMissing",
                "external",
                "deep",
                "trailing",
                "error",
                "mixed"
            })
    void rejectsInvalidStsResponsesWithoutResolvingEntitiesOrFallingBack(String fault) throws Exception {
        Path tokenFile = Files.writeString(directory.resolve("token"), IDENTITY);
        try (var fixture = new Fixture();
                var wire = fixture.wire(
                        settings("AWS_ROLE_ARN", ROLE, "AWS_WEB_IDENTITY_TOKEN_FILE", tokenFile.toString()))) {
            fixture.fault = fault;
            assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                    .isInstanceOf(IOException.class)
                    .hasMessageNotContaining(KEY)
                    .hasMessageNotContaining(SECRET)
                    .hasMessageNotContaining("fixture-private")
                    .hasNoCause();
            assertThat(fixture.calls).containsExactly("POST /");
            assertThat(fixture.uploads).isEmpty();
        }
    }

    @Test
    void invalidIdentityDropsOnlyItsBatchAndCannotLeakIntoMetricsOrLaterUploads() throws Exception {
        try (var fixture = new Fixture();
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            var model = LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider");
            var wire = fixture.wire(settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", ECS_PATH));
            fixture.fault = "disabled";
            try (var worker =
                    LlmObjectUsageExporter.start("Amazon S3", fixture.http, usage, wire, metrics.s3Export())) {
                for (int attempt = 1; attempt <= 2; attempt++) {
                    var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(usage.finish(
                                    key, SUCCESS, new LlmUsageStore.Counts(5, attempt, 1L, 5 + attempt), 19, 7L))
                            .isTrue();
                    if (attempt == 1) {
                        assertThat(fixture.deliveredIdentity.await(3, TimeUnit.SECONDS))
                                .isTrue();
                        fixture.fault = "";
                    }
                }
            }
            assertThat(fixture.uploads).hasSize(1);
            assertThat(fixture.uploads.remove())
                    .contains("\"total_tokens\":7")
                    .doesNotContain("\"total_tokens\":6", KEY, SECRET);
            assertThat(fixture.signed).containsExactly("temporary-2");
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 1",
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 1")
                    .doesNotContain("private-caller", KEY, SECRET, "temporary");
            assertThat(usage.aggregate(LlmRegistry.PLATFORM, "private-caller", null, null)
                            .attempts())
                    .isEqualTo(2);
        }
    }

    @Test
    void rejectsTaskCredentialsThatCarryASimultaneousError() throws Exception {
        try (var fixture = new Fixture();
                var wire = fixture.wire(settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", ECS_PATH))) {
            fixture.fault = "disabled";
            assertThatThrownBy(() -> wire.request(EVENTS, deadline()))
                    .isInstanceOf(IOException.class)
                    .hasNoCause();
            assertThat(fixture.uploads).isEmpty();
            assertThat(fixture.calls).containsExactly("GET " + ECS_PATH);
            fixture.fault = "";
            assertThat(wire.request(EVENTS, deadline()).headers()).containsEntry("x-amz-security-token", "temporary-2");
        }
    }

    @Test
    void metadataThatStallsAfterHeadersHasNoSeparateTimeoutAndCannotReachTheNextStep() throws Exception {
        try (var fixture = new Fixture();
                var wire = fixture.wire(settings())) {
            fixture.fault = "stall";
            long start = System.nanoTime();
            try {
                assertThatThrownBy(() -> wire.request(EVENTS, start + TimeUnit.SECONDS.toNanos(1)))
                        .isInstanceOf(HttpTimeoutException.class);
                assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(4));
                assertThat(fixture.calls).containsExactly("PUT " + TOKEN_PATH);
                assertThat(fixture.uploads).isEmpty();
            } finally {
                fixture.release.countDown();
            }
        }
    }

    @Test
    void sourceValidationNeverIncludesSensitiveValuesOrPathsInDiagnostics() throws Exception {
        var keys = new LlmAwsIdentity.Keys(KEY, SECRET, "temporary-session", Instant.now());
        assertThat(keys.toString()).doesNotContain(SECRET, KEY, "temporary-session");
        try (var fixture = new Fixture()) {
            for (var env : List.of(
                    settings(
                            "AWS_ROLE_ARN",
                            "arn:aws:iam::111122223333:role/" + "a".repeat(2048),
                            "AWS_WEB_IDENTITY_TOKEN_FILE",
                            "/fixture-private"),
                    settings("AWS_ROLE_ARN", ROLE, "AWS_WEB_IDENTITY_TOKEN_FILE", "/fixture-private\u0000suffix"))) {
                assertThatThrownBy(() -> fixture.wire(env))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasNoCause()
                        .hasMessageNotContaining("fixture-private");
            }
            assertThat(fixture.calls).isEmpty();
        }
    }

    @Test
    void shortLivedSessionsRefreshBeforeTheNextDelivery() throws Exception {
        try (var fixture = new Fixture();
                var wire = fixture.wire(settings("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", ECS_PATH))) {
            fixture.fault = "short";
            assertThat(wire.request(EVENTS, deadline()).headers()).containsEntry("x-amz-security-token", "temporary-1");
            assertThat(wire.request(EVENTS, deadline()).headers()).containsEntry("x-amz-security-token", "temporary-2");
            assertThat(fixture.calls).containsExactly("GET " + ECS_PATH, "GET " + ECS_PATH);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ApacheLlmTransport http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
        final HttpServer server;
        final URI origin;
        final LinkedBlockingQueue<String> calls = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> tokens = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> forms = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> uploads = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> signed = new LinkedBlockingQueue<>();
        final AtomicInteger unsigned = new AtomicInteger();
        final AtomicInteger issued = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch deliveredIdentity = new CountDownLatch(1);
        volatile int uploadStatus = 200;
        volatile String fault = "";

        Fixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            server.createContext("/", this::respond);
            server.start();
        }

        LlmUsageExportWorker.TimedWire wire(Map<String, String> settings) {
            return LlmS3UsageExporter.wire(settings, http, origin);
        }

        private void respond(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().toString();
                calls.add(exchange.getRequestMethod() + " " + path);
                var headers = exchange.getRequestHeaders();
                if (path.startsWith("/clever/llm-usage/")) {
                    if (!"PUT".equals(exchange.getRequestMethod())
                            || !"*".equals(headers.getFirst("if-none-match"))
                            || !headers.get("authorization").getFirst().contains(KEY + "/")) unsigned.incrementAndGet();
                    signed.add(headers.getFirst("x-amz-security-token"));
                    try (var stream = new GZIPInputStream(
                            new ByteArrayInputStream(exchange.getRequestBody().readAllBytes()))) {
                        String body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(uploadStatus, -1);
                        uploads.add(body);
                    }
                    return;
                }
                String reply;
                if (path.equals(TOKEN_PATH)) {
                    tokens.add("ttl:" + headers.getFirst("x-aws-ec2-metadata-token-ttl-seconds"));
                    reply = fault.equals("badToken") ? "invalid\r\nname" : "imdsv2-session";
                } else if (path.equals(ROLE_PATH)) {
                    tokens.add(headers.getFirst("x-aws-ec2-metadata-token"));
                    reply = switch (fault) {
                        case "badRole" -> "../other";
                        case "dotRole" -> ".";
                        case "parentRole" -> "..";
                        case "multipleRoles" -> "role\nother";
                        default -> "team-role\n";
                    };
                } else {
                    String bearer =
                            headers.getFirst(path.startsWith(ROLE_PATH) ? "x-aws-ec2-metadata-token" : "authorization");
                    tokens.add(bearer == null ? "absent" : bearer);
                    int index = issued.incrementAndGet();
                    String expires =
                            switch (fault) {
                                case "expired" -> "2001-01-01T00:00:00Z";
                                case "badDate" -> "fixture-private";
                                case "short" -> Instant.now().plusSeconds(10).toString();
                                case "farFuture" ->
                                    Instant.now().plusSeconds(86401).toString();
                                default -> Instant.now().plusSeconds(3600).toString();
                            };
                    if (path.equals("/")) {
                        if (!"application/x-www-form-urlencoded".equals(headers.getFirst("content-type")))
                            throw new IOException();
                        forms.add(URLDecoder.decode(
                                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII),
                                StandardCharsets.UTF_8));
                        exchange.getResponseHeaders().set("Content-Type", "text/xml");
                        reply = xml(expires, index);
                    } else {
                        String body =
                                """
                                {"Code":"Success","AccessKeyId":"%s","SecretAccessKey":"%s","Token":"temporary-%d","Expiration":"%s"}
                                """
                                        .formatted(KEY, SECRET, index, expires);
                        if (!path.startsWith(ROLE_PATH) && !fault.equals("disabled"))
                            body = body.replace("\"Code\":\"Success\",", "");
                        reply = switch (fault) {
                            case "disabled" -> body.replace("Success", "Disabled");
                            case "invalid" -> body.replace("\"Code\":\"Success\",", "");
                            case "missing" -> body.replace("Token", "NotToken");
                            case "missingSecret" -> body.replace("SecretAccessKey", "MissingSecret");
                            case "missingExpiration" -> body.replace("Expiration", "NoExpiration");
                            case "duplicate" -> body.replace("{", "{\"Expiration\":\"late\",");
                            case "mixed" -> body.replace("{", "{\"Error\":{\"Code\":\"Unavailable\"},");
                            case "lowerMixed" -> body.replace("{", "{\"error\":\"unavailable\",");
                            case "wrongKey" -> body.replace("\"" + KEY + "\"", "true");
                            case "illegalSession" -> body.replace("temporary-", "fixture-private\\n");
                            case "malformed" -> "not JSON";
                            case "oversize" -> " ".repeat(33000) + body;
                            default -> body;
                        };
                    }
                }
                if (fault.equals("redirect")) exchange.getResponseHeaders().set("Location", origin + "/other");
                var bytes = reply.getBytes(StandardCharsets.UTF_8);
                int status =
                        switch (fault) {
                            case "error" -> 500;
                            case "redirect" -> 302;
                            default -> 200;
                        };
                exchange.sendResponseHeaders(status, bytes.length);
                if (fault.equals("stall")) {
                    exchange.getResponseBody().write(bytes[0]);
                    exchange.getResponseBody().flush();
                    try {
                        release.await(8, TimeUnit.SECONDS);
                    } catch (InterruptedException stopping) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                exchange.getResponseBody().write(bytes);
                deliveredIdentity.countDown();
            }
        }

        private String xml(String expires, int index) {
            String valid =
                    """
                <AssumeRoleWithWebIdentityResponse xmlns="%s">
                  <AssumeRoleWithWebIdentityResult>
                    <Credentials>
                      <AccessKeyId>%s</AccessKeyId>
                      <SecretAccessKey>%s</SecretAccessKey>
                      <SessionToken>temporary-%d</SessionToken>
                      <Expiration>%s</Expiration>
                    </Credentials>
                  </AssumeRoleWithWebIdentityResult>
                  <ResponseMetadata><RequestId>fixture-private</RequestId></ResponseMetadata>
                </AssumeRoleWithWebIdentityResponse>
                """
                            .formatted(XMLNS, KEY, SECRET, index, expires);
            return switch (fault) {
                case "badRoot" -> valid.replace("AssumeRoleWithWebIdentityResponse", "Other");
                case "namespace" -> valid.replace(XMLNS, "urn:wrong");
                case "outside" -> valid.replace("AssumeRoleWithWebIdentityResult", "ResponseMetadata");
                case "xmlDuplicate" ->
                    valid.replace("<AccessKeyId>", "<AccessKeyId>fixture-private</AccessKeyId><AccessKeyId>");
                case "duplicateSection" -> valid.replace("</Credentials>", "</Credentials><Credentials/>");
                case "mixed" ->
                    valid.replace("<ResponseMetadata>", "<Error><Code>Denied</Code></Error><ResponseMetadata>");
                case "nested" -> valid.replace(KEY, "<Key>" + KEY + "</Key>");
                case "xmlMissing" -> valid.replace("SessionToken", "Token");
                case "malformed" -> valid.substring(0, valid.length() - 4);
                case "deep" -> valid.replace("fixture-private", "<A>".repeat(50) + "abc" + "</A>".repeat(50));
                case "external" ->
                    "<!DOCTYPE response [<!ENTITY external SYSTEM \"" + origin + "/other\">]>"
                            + valid.replace(KEY, "&external;");
                case "trailing" -> valid + "<other/>";
                default -> valid;
            };
        }

        @Override
        public void close() {
            server.stop(0);
            http.close();
        }
    }
}
