package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class LlmStreamUsageHttpTest {
    private final String provider = id();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    enum StreamReport {
        LATE,
        DECREASING,
        EARLY,
        AFTER_START,
        NO_STOP,
        MIXED,
        OUTER,
        TEXT,
        NESTED,
        NESTED_NULL,
        EMPTY,
        CANCELLED;

        private static final String FULL =
                """
                {"input_tokens":5,"output_tokens":3,"cache_read_input_tokens":2,"cache_creation_input_tokens":4}""";

        String events() {
            String start = this == DECREASING || this == AFTER_START || this == MIXED || this == OUTER || this == TEXT
                    ? "\"type\":\"message\",\"usage\":" + FULL + ","
                    : "";
            if (this == NESTED || this == NESTED_NULL) {
                var error = this == NESTED ? "{\"message\":\"private-error\"}" : "null";
                start = "\"type\":\"message\",\"error\":" + error + ",\"usage\":" + FULL + ",";
            }
            String prefix =
                    """
                data: {"type":"message_start","message":{%s"id":"msg_12","role":"assistant","content":[],"model":"vendor-claude","stop_reason":null}}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"received"}}

                data: {"type":"content_block_stop","index":0}

                """
                            .formatted(start);
            if (this == OUTER || this == TEXT) {
                String event = this == OUTER ? "message_start" : "content_block_delta";
                String type = "\"type\":\"" + event + "\"";
                prefix = prefix.replace(type, type + ",\"error\":{\"message\":\"private-error\"}");
            }
            if (this == EARLY || this == AFTER_START || this == CANCELLED) return prefix;
            String counts =
                    switch (this) {
                        case EMPTY -> "{}";
                        case MIXED -> "{\"output_tokens\":30}";
                        case DECREASING ->
                            """
                    {"input_tokens":1,"output_tokens":0,"cache_read_input_tokens":1,"cache_creation_input_tokens":5}""";
                        default -> FULL;
                    };
            var error = this == MIXED ? "\"error\":{\"message\":\"private-error\"}," : "\"error\":null,";
            return prefix + "data: {" + error
                    + "\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":" + counts
                    + "}\n\n" + (this == NO_STOP ? "" : "data: {\"type\":\"message_stop\"}\n\n");
        }
    }

    // Input and cache counts are cumulative. Native Messages keeps an initial output floor,
    // while Chat and Responses use the terminal output, including an explicit zero.
    @ParameterizedTest
    @CsvSource({
        "messages,LATE,11,3,15.5",
        "chat/completions,LATE,11,3,15.5",
        "responses,LATE,11,3,15.5",
        "messages,DECREASING,12,3,16.5",
        "chat/completions,DECREASING,12,0,10.5",
        "responses,DECREASING,12,0,10.5",
        "messages,NO_STOP,11,3,15.5",
        "chat/completions,NO_STOP,11,3,15.5",
        "responses,NO_STOP,11,3,15.5",
        "messages,EARLY,,,",
        "chat/completions,EARLY,,,",
        "responses,EARLY,,,",
        "messages,AFTER_START,11,3,15.5",
        "chat/completions,AFTER_START,,,",
        "responses,AFTER_START,,,",
        "messages,MIXED,11,3,15.5",
        "chat/completions,MIXED,,,",
        "responses,MIXED,,,",
        "messages,OUTER,,,",
        "chat/completions,OUTER,,,",
        "responses,OUTER,,,",
        "messages,TEXT,11,3,15.5",
        "chat/completions,TEXT,,,",
        "responses,TEXT,,,",
        "chat/completions,NESTED,,,",
        "responses,NESTED,,,",
        "chat/completions,NESTED_NULL,11,3,15.5",
        "responses,NESTED_NULL,11,3,15.5",
        "messages,EMPTY,,,",
        "chat/completions,EMPTY,,,",
        "responses,EMPTY,,,",
        "messages,CANCELLED,,,",
        "chat/completions,CANCELLED,,,",
        "responses,CANCELLED,,,"
    })
    void reconcilesDelayedUsageOnceAndStillRequiresMessageStop(
            String route, StreamReport response, Long input, Long output, String cost) throws Exception {
        try (var db = openDatabase()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            verify(db, route, response, input, output, cost);
        }
    }

    static void verifyExternal(HikariDataSource db) throws Exception {
        new LlmStreamUsageHttpTest().verify(db, "messages", StreamReport.LATE, 11L, 3L, "15.5");
        new LlmStreamUsageHttpTest().verify(db, "chat/completions", StreamReport.DECREASING, 12L, 0L, "10.5");
        new LlmStreamUsageHttpTest().verify(db, "responses", StreamReport.NO_STOP, 11L, 3L, "15.5");
        new LlmStreamUsageHttpTest().verify(db, "messages", StreamReport.EARLY, null, null, null);
    }

    private void verify(HikariDataSource db, String route, StreamReport response, Long input, Long output, String cost)
            throws Exception {
        var capability =
                route.equals("responses") ? LlmRegistry.Capability.RESPONSES_BRIDGE : LlmRegistry.Capability.CHAT;
        exercise(
                db,
                "anthropic",
                capability,
                response.events(),
                response == StreamReport.CANCELLED,
                (gateway, token, usage, team) -> {
                    var settled = new LinkedBlockingQueue<LlmUsageStore.Key>();
                    usage.observeSettledUsage(settled::add);

                    String path = "/v1/" + route;
                    String request =
                            switch (route) {
                                case "responses" ->
                                    """
                    {"model":"claude","input":"hello","store":false,"stream":true}""";
                                case "messages" ->
                                    """
                    {"model":"claude","max_tokens":16,"messages":[{"role":"user","content":"hello"}],"stream":true}""";
                                default ->
                                    """
                    {"model":"claude","messages":[{"role":"user","content":"hello"}],"stream":true,"stream_options":{"include_usage":true}}""";
                            };
                    boolean success = response == StreamReport.LATE
                            || response == StreamReport.DECREASING
                            || response == StreamReport.NESTED_NULL;
                    boolean cancelled = response == StreamReport.CANCELLED;
                    if (response == StreamReport.LATE) {
                        assertThat(gateway.post(path, "invalid", request).statusCode())
                                .isEqualTo(401);
                        assertThat(calls).isEmpty();
                    }
                    String receipt;
                    try {
                        if (cancelled) {
                            var result = gateway.postStream(path, token, request, Map.of());
                            try (var body = result.body()) {
                                assertThat(result.statusCode()).isEqualTo(200);
                                assertThat(body.read()).isNotEqualTo(-1);
                                receipt = result.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow();
                            }
                        } else {
                            var result = gateway.post(path, token, request);
                            var wire = result.body();
                            boolean invalidStart = response == StreamReport.NESTED || response == StreamReport.OUTER;
                            assertThat(result.statusCode()).as(wire).isEqualTo(invalidStart ? 502 : 200);
                            receipt = result.headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow();
                            assertThat(wire).doesNotContain("vendor-claude", "key-anthropic", "private-error");
                            if (response == StreamReport.TEXT) assertThat(wire).doesNotContain("received");
                            else if (!invalidStart) assertThat(wire).contains("received");
                            if (invalidStart) {
                                assertThat(wire)
                                        .contains("error")
                                        .doesNotContain("received", "response.completed", "[DONE]");
                            } else if (!success) {
                                assertThat(wire)
                                        .contains("error")
                                        .doesNotContain("event: message_stop", "response.completed", "[DONE]");
                            } else if (route.equals("messages")) {
                                assertThat(wire)
                                        .contains(
                                                "event: message_stop", "\"type\":\"message\"", "\"model\":\"claude\"");
                                if (response == StreamReport.DECREASING)
                                    assertThat(wire).contains("\"input_tokens\":1", "\"output_tokens\":0");
                            } else {
                                assertThat(wire)
                                        .contains(
                                                route.equals("responses") ? "response.completed" : "[DONE]",
                                                "\"total_tokens\":" + (input + output),
                                                "\"cached_tokens\":2",
                                                "\"cache_write_tokens\":" + (input - 7));
                            }
                        }
                        assertThat(settled.poll(4, TimeUnit.SECONDS)).isEqualTo(new LlmUsageStore.Key(receipt, 1));
                    } finally {
                        release.countDown();
                    }
                    assertThat(calls).singleElement().satisfies(call -> {
                        assertThat(call.path()).isEqualTo("/v1/messages");
                        assertThat(call.apiKey()).isEqualTo("key-anthropic");
                        assertThat(call.body().path("stream").booleanValue()).isTrue();
                        assertThat(call.body().path("model").asText()).isEqualTo("vendor-claude");
                    });
                    assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
                        assertThat(attempt.outcome())
                                .isEqualTo(success ? "SUCCESS" : cancelled ? "CLIENT_CLOSED" : "UPSTREAM_ERROR");
                        assertThat(attempt.usageState()).isEqualTo(success ? "provider_reported" : "incomplete");
                        assertThat(attempt.inputTokens()).isEqualTo(input);
                        assertThat(attempt.outputTokens()).isEqualTo(output);
                        assertThat(attempt.totalTokens()).isEqualTo(input == null ? null : input + output);
                    });
                    var ledger = usage.aggregate(team, null, null);
                    assertThat(ledger.requests()).isOne();
                    assertThat(ledger.attempts()).isOne();
                    assertThat(ledger.pending()).isZero();
                    assertThat(ledger.incomplete()).isEqualTo(success ? 0 : 1);
                    assertThat(ledger.reported()).isEqualTo(success ? 1 : 0);
                    assertThat(ledger.estimates().attempts()).isZero();
                    if (input == null) {
                        assertThat(ledger.total()).isNull();
                    } else {
                        assertThat(ledger.total()).isEqualByComparingTo(BigDecimal.valueOf(input + output));
                        assertThat(ledger.cached()).isEqualByComparingTo("2");
                        assertThat(ledger.cacheCreation()).isEqualByComparingTo(BigDecimal.valueOf(input - 7));
                    }
                    assertThat(usage.spend().totals(team, null, null, provider))
                            .singleElement()
                            .satisfies(totals -> {
                                assertThat(totals.estimated()).isEqualByComparingTo(cost == null ? "0" : cost);
                                assertThat(totals.uncertain()).isEqualByComparingTo(cost == null ? "25" : "0");
                                assertThat(totals.held()).isZero();
                            });
                    verifyQuota(db, team, input == null ? 1 : input + output);
                    assertThat(settled).isEmpty();
                });
    }

    enum ChatReport {
        SEPARATE,
        COMBINED,
        REPEATED,
        NO_DONE,
        CANCELLED,
        MIXED_AFTER,
        MIXED_FIRST,
        NULL_ERROR,
        MULTIPLE,
        TOOLS;

        String wire() {
            var usage =
                    """
                 {"prompt_tokens":5,"completion_tokens":3,"total_tokens":8,
                 "prompt_tokens_details":{"cached_tokens":2,"cache_write_tokens":1}}"""
                            .replace("\n", "");
            var early = "{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}";
            var tool =
                    """
                 {"tool_calls":[{"index":0,"id":"call_xyz","type":"function","function":{"name":"details","arguments":"{}"}}]}""";
            var content = this == TOOLS ? tool : "{\"content\":\"Paris\"}";
            String choices = "{\"index\":0,\"delta\":" + content + ",\"finish_reason\":null}";
            if (this == MULTIPLE) choices += ",{\"index\":1,\"delta\":{\"content\":\"Lyon\"},\"finish_reason\":null}";
            String head = chunk(choices, this == REPEATED ? early : null);
            if (this == CANCELLED) return head;
            String stop = this == TOOLS ? "tool_calls" : "stop";
            String finish = "{\"index\":0,\"delta\":{},\"finish_reason\":\"" + stop + "\"}";
            if (this == MULTIPLE) finish += ",{\"index\":1,\"delta\":{},\"finish_reason\":\"stop\"}";
            String mixed = chunk("", usage.replace("\"total_tokens\":8", "\"total_tokens\":42"))
                    .replace("{\"id\"", "{\"error\":{\"message\":\"private-error\"},\"id\"");
            String trailing =
                    switch (this) {
                        case MIXED_AFTER, MIXED_FIRST -> mixed;
                        case SEPARATE, REPEATED -> chunk("", usage);
                        case NULL_ERROR -> chunk("", usage).replace("{\"id\"", "{\"error\":null,\"id\"");
                        default -> "";
                    };
            boolean merged = this != SEPARATE && this != MIXED_FIRST && this != NULL_ERROR;
            return head + chunk(finish, merged ? usage : null) + trailing + (this == NO_DONE ? "" : "data: [DONE]\n\n");
        }

        private static String chunk(String choices, String usage) {
            return "data: {\"id\":\"cmpl_fixture\",\"model\":\"vendor-chat\",\"object\":\"chat.completion.chunk\","
                    + "\"created\":17,\"choices\":[" + choices + "]" + (usage == null ? "" : ",\"usage\":" + usage)
                    + "}\n\n";
        }
    }

    @ParameterizedTest
    @CsvSource({
        "none,SEPARATE",
        "empty,SEPARATE",
        "hide,SEPARATE",
        "show,SEPARATE",
        "none,COMBINED",
        "empty,COMBINED",
        "hide,COMBINED",
        "show,COMBINED",
        "hide,REPEATED",
        "show,REPEATED",
        "show,NO_DONE",
        "show,CANCELLED",
        "hide,MIXED_AFTER",
        "show,MIXED_AFTER",
        "hide,MIXED_FIRST",
        "show,MIXED_FIRST",
        "show,NULL_ERROR",
        "show,MULTIPLE",
        "hide,MULTIPLE",
        "show,TOOLS",
        "hide,TOOLS"
    })
    void chatUsageIsRequestedIndependentlyOfItsCallerProjection(String options, ChatReport response) throws Exception {
        try (var db = openDatabase()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            exercise(
                    db,
                    "openai",
                    LlmRegistry.Capability.CHAT,
                    response.wire(),
                    response == ChatReport.CANCELLED,
                    (gateway, token, usage, team) -> {
                        String path = "/v1/chat/completions";
                        var body = OpenAiChatJson.JSON
                                .createObjectNode()
                                .put("model", "chat")
                                .put("stream", true);
                        body.putArray("messages")
                                .addObject()
                                .put("role", "user")
                                .put("content", "hello");
                        if (!options.equals("none")) {
                            var callerOptions = body.putObject("stream_options");
                            if (!options.equals("empty")) callerOptions.put("include_usage", options.equals("show"));
                        }
                        if (response == ChatReport.MULTIPLE) body.put("n", 2);
                        if (response == ChatReport.TOOLS) {
                            body.putArray("tools")
                                    .addObject()
                                    .put("type", "function")
                                    .putObject("function")
                                    .put("name", "details")
                                    .putObject("parameters")
                                    .put("type", "object");
                        }
                        var notifications = new LinkedBlockingQueue<LlmUsageStore.Key>();
                        usage.observeSettledUsage(notifications::add);
                        if (options.equals("empty")) {
                            var invalid = body.deepCopy();
                            invalid.withObjectProperty("stream_options").put("continuous_usage_stats", true);
                            var rejected = gateway.post(path, token, invalid.toString());
                            assertThat(rejected.statusCode())
                                    .as(rejected.body())
                                    .isEqualTo(400);
                            assertThat(rejected.body()).contains("stream_options");
                            assertThat(calls).isEmpty();
                            assertThat(usage.aggregate(team, null, null).attempts())
                                    .isZero();
                        }
                        String receipt;
                        boolean cancelled = response == ChatReport.CANCELLED;
                        boolean failed = response == ChatReport.NO_DONE
                                || response == ChatReport.MIXED_AFTER
                                || response == ChatReport.MIXED_FIRST;
                        boolean estimated = cancelled || response == ChatReport.MIXED_FIRST;
                        try {
                            if (cancelled) {
                                var result = gateway.postStream(path, token, body.toString(), Map.of());
                                try (var input = result.body()) {
                                    assertThat(result.statusCode()).isEqualTo(200);
                                    assertThat(input.read()).isNotEqualTo(-1);
                                    receipt = result.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow();
                                }
                            } else {
                                var result = gateway.post(path, token, body.toString());
                                String wire = result.body();
                                assertThat(result.statusCode()).as(wire).isEqualTo(200);
                                receipt = result.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow();
                                assertThat(wire)
                                        .contains("\"model\":\"chat\"")
                                        .doesNotContain("vendor-chat", "key-openai");
                                if (response == ChatReport.TOOLS)
                                    assertThat(wire)
                                            .contains("\"finish_reason\":\"tool_calls\"", "call_xyz", "details");
                                else assertThat(wire).contains("Paris", "\"finish_reason\":\"stop\"");
                                if (response == ChatReport.MULTIPLE)
                                    assertThat(wire).contains("Lyon", "\"index\":1");
                                if (failed) {
                                    assertThat(wire)
                                            .contains("upstream_error")
                                            .doesNotContain("[DONE]", "total_tokens", "private-error");
                                } else {
                                    var frames = wire.lines()
                                            .filter(line -> line.startsWith("data: "))
                                            .map(line -> line.substring(6))
                                            .toList();
                                    assertThat(frames.getLast()).isEqualTo("[DONE]");
                                    var decoded = frames.subList(0, frames.size() - 1).stream()
                                            .map(value -> OpenAiChatJson.JSON.readTree(value))
                                            .toList();
                                    var reports = decoded.stream()
                                            .filter(frame -> frame.hasNonNull("usage"))
                                            .toList();
                                    if (options.equals("show")) {
                                        assertThat(reports).containsExactly(decoded.getLast());
                                        var last = decoded.getLast();
                                        assertThat(last.path("choices").isArray())
                                                .isTrue();
                                        assertThat(last.path("choices").size()).isZero();
                                        assertThat(last.path("id").textValue()).isEqualTo("cmpl_fixture");
                                        assertThat(last.path("created").longValue())
                                                .isEqualTo(17);
                                        assertThat(last.at("/usage/total_tokens")
                                                        .longValue())
                                                .isEqualTo(8);
                                        assertThat(last.at("/usage/prompt_tokens_details/cached_tokens")
                                                        .longValue())
                                                .isEqualTo(2);
                                        assertThat(last.at("/usage/prompt_tokens_details/cache_write_tokens")
                                                        .longValue())
                                                .isOne();
                                    } else {
                                        assertThat(reports).isEmpty();
                                        assertThat(wire).doesNotContain("\"usage\"");
                                        assertThat(decoded)
                                                .allMatch(frame ->
                                                        frame.path("choices").size() > 0);
                                    }
                                }
                            }
                            assertThat(notifications.poll(4, TimeUnit.SECONDS))
                                    .isEqualTo(new LlmUsageStore.Key(receipt, 1));
                        } finally {
                            release.countDown();
                        }
                        assertThat(calls).singleElement().satisfies(call -> {
                            assertThat(call.path()).isEqualTo(path);
                            assertThat(call.authorization()).isEqualTo("Bearer key-openai");
                            assertThat(call.body()
                                            .at("/stream_options/include_usage")
                                            .booleanValue())
                                    .isTrue();
                            assertThat(call.body().path("model").textValue()).isEqualTo("vendor-chat");
                        });
                        var diagnostics = usage.diagnostics(team, receipt);
                        assertThat(diagnostics).hasSize(1);
                        var attempt = diagnostics.getFirst();
                        assertThat(attempt.outcome())
                                .isEqualTo(cancelled ? "CLIENT_CLOSED" : failed ? "UPSTREAM_ERROR" : "SUCCESS");
                        assertThat(attempt.usageState())
                                .isEqualTo(
                                        estimated
                                                ? "estimated_incomplete"
                                                : failed ? "incomplete" : "provider_reported");
                        var ledger = usage.aggregate(team, null, null);
                        assertThat(ledger.attempts()).isOne();
                        assertThat(ledger.pending()).isZero();
                        assertThat(ledger.estimates().attempts()).isEqualTo(estimated ? 1 : 0);
                        if (estimated) {
                            assertThat(attempt.inputTokens()).isPositive();
                            assertThat(attempt.outputTokens()).isPositive();
                            assertThat(attempt.totalTokens()).isEqualTo(attempt.inputTokens() + attempt.outputTokens());
                        } else {
                            assertThat(attempt.totalTokens()).isEqualTo(8);
                            assertThat(attempt.inputTokens()).isEqualTo(5);
                            assertThat(attempt.outputTokens()).isEqualTo(3);
                            assertThat(ledger.cached()).isEqualByComparingTo("2");
                            assertThat(ledger.cacheCreation()).isEqualByComparingTo("1");
                        }
                        assertThat(usage.spend().totals(team, null, null, provider))
                                .singleElement()
                                .satisfies(totals -> {
                                    var charged = estimated ? BigDecimal.ZERO : new BigDecimal("9.5");
                                    assertThat(totals.estimated()).isEqualByComparingTo(charged);
                                    assertThat(totals.uncertain()).isEqualByComparingTo(estimated ? "25" : "0");
                                    assertThat(totals.held()).isZero();
                                });
                        verifyQuota(db, team, attempt.totalTokens());
                        assertThat(notifications).isEmpty();
                    });
        }
    }

    private static final String CONTINUOUS = "CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS";
    private Map<String, String> settings = Map.of();
    private boolean mixedTargets;
    private boolean cachedPolicy;

    private static String runningUsage(String end) {
        String first = ChatReport.chunk(
                "{\"index\":0,\"delta\":{\"content\":\"Par\"},\"finish_reason\":null}",
                "{\"prompt_tokens\":5,\"completion_tokens\":1,\"total_tokens\":6}");
        String second = ChatReport.chunk(
                "{\"index\":0,\"delta\":{\"content\":\"is\"},\"finish_reason\":null}",
                "{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}");
        String finalReport =
                """
             {"prompt_tokens":5,"completion_tokens":3,"total_tokens":8,
             "prompt_tokens_details":{"cached_tokens":2,"cache_write_tokens":1}}"""
                        .replace("\n", "");
        String finish = ChatReport.chunk(
                "{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}",
                switch (end) {
                    case "combined" -> finalReport;
                    case "both" -> "{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}";
                    default -> null;
                });
        String trailing =
                switch (end) {
                    case "interim", "combined" -> "data: [DONE]\n\n";
                    case "missing-marker" -> ChatReport.chunk("", finalReport);
                    default -> ChatReport.chunk("", finalReport) + "data: [DONE]\n\n";
                };
        if ("closed".equals(end)) return first + second;
        return first + second + finish + trailing;
    }

    @ParameterizedTest
    @CsvSource({
        "true,true,both",
        "true,false,both",
        "true,,both",
        "false,true,both",
        "false,false,both",
        "true,true,combined",
        "true,true,separate",
        "true,true,interim",
        "true,false,interim",
        "true,true,missing-marker",
        "true,false,missing-marker",
        "true,true,closed"
    })
    void forwardsOnlyAnExplicitBooleanAndNeverSumsProgress(boolean continuous, Boolean include, String end)
            throws Exception {
        settings = Map.of(CONTINUOUS, "true");
        try (var db = openDatabase()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            boolean closed = end.equals("closed");
            boolean incomplete = end.equals("missing-marker") || closed;
            boolean estimate = end.equals("interim") || closed;
            exercise(
                    db,
                    "openai",
                    LlmRegistry.Capability.CHAT,
                    runningUsage(end),
                    closed,
                    (gateway, token, usage, team) -> {
                        var body = OpenAiChatJson.JSON
                                .createObjectNode()
                                .put("model", "chat")
                                .put("stream", true);
                        body.putArray("messages")
                                .addObject()
                                .put("role", "user")
                                .put("content", "hello");
                        var options = body.putObject("stream_options").put("continuous_usage_stats", continuous);
                        if (include != null) options.put("include_usage", include);
                        var notices = new LinkedBlockingQueue<LlmUsageStore.Key>();
                        usage.observeSettledUsage(notices::add);
                        String path = "/v1/chat/completions";
                        assertThat(gateway.post(path, "invalid", body.toString())
                                        .statusCode())
                                .isEqualTo(401);
                        assertThat(calls).isEmpty();
                        String receipt;
                        try {
                            if (closed) {
                                var result = gateway.postStream(path, token, body.toString(), Map.of());
                                receipt = result.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow();
                                try (var stream = result.body();
                                        var reader = new java.io.BufferedReader(
                                                new java.io.InputStreamReader(stream, StandardCharsets.UTF_8))) {
                                    assertThat(result.statusCode()).isEqualTo(200);
                                    assertThat(reader.readLine())
                                            .contains("Par")
                                            .doesNotContain("usage");
                                    assertThat(reader.readLine()).isEmpty();
                                    assertThat(reader.readLine()).contains("is").doesNotContain("usage");
                                }
                            } else {
                                var result = gateway.post(path, token, body.toString());
                                String reply = result.body();
                                receipt = result.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow();
                                assertThat(result.statusCode()).as(reply).isEqualTo(200);
                                assertThat(reply)
                                        .contains("Par", "is", "\"finish_reason\":\"stop\"")
                                        .doesNotContain("\"total_tokens\":6", "\"total_tokens\":7", "vendor-chat");
                                if (incomplete)
                                    assertThat(reply).contains("upstream_error").doesNotContain("[DONE]");
                                else assertThat(reply).endsWith("data: [DONE]\n\n");
                                if (Boolean.TRUE.equals(include) && !estimate && !incomplete) {
                                    assertThat(reply)
                                            .containsOnlyOnce("\"usage\"")
                                            .contains("\"total_tokens\":8", "\"choices\":[]", "\"cached_tokens\":2");
                                    assertThat(reply.indexOf("\"usage\""))
                                            .isGreaterThan(reply.indexOf("\"finish_reason\":\"stop\""));
                                } else assertThat(reply).doesNotContain("\"usage\"");
                            }
                            assertThat(notices.poll(4, TimeUnit.SECONDS)).isEqualTo(new LlmUsageStore.Key(receipt, 1));
                        } finally {
                            release.countDown();
                        }
                        assertThat(calls).singleElement().satisfies(call -> {
                            var sent = call.body().path("stream_options");
                            assertThat(sent.size()).isEqualTo(2);
                            assertThat(sent.path("include_usage").booleanValue())
                                    .isTrue();
                            assertThat(sent.path("continuous_usage_stats").isBoolean())
                                    .isTrue();
                            assertThat(sent.path("continuous_usage_stats").booleanValue())
                                    .isEqualTo(continuous);
                        });
                        assertThat(usage.diagnostics(team, receipt))
                                .singleElement()
                                .satisfies(attempt -> {
                                    assertThat(attempt.outcome())
                                            .isEqualTo(
                                                    closed
                                                            ? "CLIENT_CLOSED"
                                                            : incomplete ? "UPSTREAM_ERROR" : "SUCCESS");
                                    if (estimate) {
                                        assertThat(attempt.usageState())
                                                .isEqualTo(incomplete ? "estimated_incomplete" : "estimated");
                                        assertThat(attempt.outputTokens()).isEqualTo(2);
                                        assertThat(attempt.totalTokens()).isEqualTo(attempt.inputTokens() + 2);
                                    } else {
                                        assertThat(attempt.usageState())
                                                .isEqualTo(incomplete ? "incomplete" : "provider_reported");
                                        assertThat(attempt.totalTokens()).isEqualTo(8);
                                    }
                                    verifyQuota(db, team, attempt.totalTokens());
                                });
                        assertThat(usage.spend().totals(team, null, null, provider))
                                .singleElement()
                                .satisfies(totals -> {
                                    assertThat(totals.estimated()).isEqualByComparingTo(estimate ? "0" : "9.5");
                                    assertThat(totals.uncertain()).isEqualByComparingTo(estimate ? "25" : "0");
                                    assertThat(totals.held()).isZero();
                                });
                        assertThat(notices).isEmpty();
                        assertThat(usage.aggregate(team, null, null).attempts()).isOne();
                    });
        }
    }

    @ParameterizedTest
    @CsvSource({
        "default,openai",
        "false,openai",
        "true,openai",
        "true,anthropic",
        "true,mixed",
        "true,azure-openai",
        "true,policy"
    })
    void aDisabledFlagOrUnsupportedContextRejectsBeforeDispatch(String mode, String targets) throws Exception {
        mixedTargets = targets.equals("mixed");
        cachedPolicy = targets.equals("policy");
        String protocol = mixedTargets || cachedPolicy ? "openai" : targets;
        settings = mode.equals("default") ? Map.of() : Map.of(CONTINUOUS, mode);
        try (var db = openDatabase()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            exercise(
                    db,
                    protocol,
                    LlmRegistry.Capability.CHAT,
                    runningUsage("both"),
                    false,
                    (gateway, token, usage, team) -> {
                        var request = OpenAiChatJson.JSON
                                .createObjectNode()
                                .put("model", protocol.equals("anthropic") ? "claude" : "chat")
                                .put("stream", true);
                        request.putArray("messages")
                                .addObject()
                                .put("role", "user")
                                .put("content", "hello");
                        request.putObject("stream_options").put("continuous_usage_stats", true);
                        String path = "/v1/chat/completions";
                        var invalid = new ArrayList<String>();
                        if (mode.equals("true") && targets.equals("openai")) {
                            for (String value : List.of("1", "null", "\"true\"", "[]", "{}", "0.0"))
                                invalid.add(request.toString().replace("_stats\":true", "_stats\":" + value));
                            invalid.add(request.toString().replace("_stats\":true", "_stats\":true,\"other\":true"));
                            invalid.add(request.toString()
                                    .replace("_stats\":true", "_stats\":true,\"include_usage\":null"));
                            invalid.add(request.deepCopy().put("stream", false).toString());
                            invalid.add(request.deepCopy().put("n", 2).toString());
                            var history = request.deepCopy();
                            history.withArrayProperty("messages")
                                    .addObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", "call_1")
                                    .put("content", "ok");
                            invalid.add(history.toString());
                            var prior = request.deepCopy();
                            prior.withArrayProperty("messages")
                                    .addObject()
                                    .put("role", "assistant")
                                    .putArray("tool_calls")
                                    .addObject()
                                    .put("id", "call_1")
                                    .put("type", "function")
                                    .putObject("function")
                                    .put("name", "lookup")
                                    .put("arguments", "{}");
                            invalid.add(prior.toString());
                            var modern = request.deepCopy();
                            modern.putArray("tools")
                                    .addObject()
                                    .put("type", "function")
                                    .putObject("function")
                                    .put("name", "lookup")
                                    .putObject("parameters")
                                    .put("type", "object");
                            invalid.add(modern.toString());
                            var legacy = request.deepCopy();
                            legacy.putArray("functions")
                                    .addObject()
                                    .put("name", "lookup")
                                    .putObject("parameters")
                                    .put("type", "object");
                            invalid.add(legacy.toString());
                            var speaking = request.deepCopy();
                            speaking.putArray("modalities").add("audio");
                            speaking.putObject("audio").put("format", "pcm16").put("voice", "alloy");
                            invalid.add(speaking.toString());
                            var listening = request.deepCopy();
                            listening
                                    .putArray("messages")
                                    .addObject()
                                    .put("role", "user")
                                    .putArray("content")
                                    .addObject()
                                    .put("type", "input_audio")
                                    .putObject("input_audio")
                                    .put("format", "wav")
                                    .put("data", "AQID");
                            invalid.add(listening.toString());
                        } else {
                            invalid.add(request.toString());
                            invalid.add(request.toString().replace("_stats\":true", "_stats\":false"));
                        }
                        for (String body : invalid) {
                            var result = gateway.post(path, token, body);
                            assertThat(result.statusCode()).as(result.body()).isEqualTo(400);
                            assertThat(result.body()).contains("stream_options");
                        }
                        assertThat(calls).isEmpty();
                        assertThat(usage.aggregate(team, null, null).requests()).isZero();
                    });
        }
    }

    private record Call(String path, String authorization, String apiKey, JsonNode body) {}

    private interface Check {
        void run(NettyHttp1TestServer gateway, String token, JdbcLlmUsageStore usage, String team) throws Exception;
    }

    private static HikariDataSource openDatabase() {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        return new HikariDataSource(pool);
    }

    private void exercise(
            HikariDataSource db,
            String protocol,
            LlmRegistry.Capability capability,
            String wire,
            boolean pause,
            Check check)
            throws Exception {
        var timeout = Duration.ofSeconds(7);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                calls.add(new Call(
                        exchange.getRequestURI().toString(),
                        headers.getFirst("Authorization"),
                        headers.getFirst("x-api-key"),
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes())));
                var bytes = wire.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, pause ? 0 : bytes.length);
                exchange.getResponseBody().write(bytes);
                if (pause) {
                    exchange.getResponseBody().flush();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        upstream.start();
        try (var transport = new ApacheLlmTransport(2, timeout)) {
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("stream-" + id(), null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("stream-" + id(), "", owner.id(), List.of())
                    .id();
            var secret = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, secret);
            var alias = protocol.equals("anthropic") ? "claude" : "chat";
            String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort()
                    + (AzureOpenAi.ADAPTER.equals(protocol) ? "?api-version=v1" : "/v1");
            registry.createProvider(
                    new LlmRegistry.Provider(provider, team, "provider", endpoint, protocol, true, true, 0),
                    "key-" + protocol);
            var model = new LlmRegistry.Model(id(), team, alias, provider, "vendor-" + alias, true, 0, capability);
            registry.createModel(model);
            if (mixedTargets) {
                var backup = id();
                registry.createProvider(
                        new LlmRegistry.Provider(backup, team, "fallback", endpoint, "anthropic", true, true, 0),
                        "fallback-key");
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup, "backup"))));
            }
            if (cachedPolicy) registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(0, null, 60));
            new JdbcLlmQuotaStore(db)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.MODEL,
                            model.id(),
                            0,
                            new LlmQuotaStore.Limits(null, 1L, null, 100L));
            var jwt = new LocalJwtService(Optional.of("stream-usage-test-only-application-secret"));
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(model.id()));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var usage = new JdbcLlmUsageStore(db);
            usage.spend()
                    .replacePricing(
                            provider,
                            "vendor-" + alias,
                            0,
                            new LlmSpendStore.Price(
                                    LlmSpendStore.Currency.USD,
                                    BigDecimal.valueOf(1_000_000),
                                    BigDecimal.valueOf(250_000),
                                    BigDecimal.valueOf(2_000_000),
                                    BigDecimal.valueOf(25)));
            var access = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            try (var adapter = new OpenAiChatAdapter(
                    transport,
                    timeout,
                    65_536,
                    65_536,
                    PlatformRuntimeMetrics.disabled(),
                    usage,
                    new AzureOpenAi(transport),
                    settings)) {
                var router = new Router();
                new OpenAiApi(access, adapter, 65_536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    check.run(gateway, jwt.issueApiToken(caller), usage, team);
                }
            }
        } finally {
            release.countDown();
            upstream.stop(0);
        }
    }

    private static void verifyQuota(HikariDataSource db, String team, long expected) throws Exception {
        try (var c = db.getConnection();
                var statement = c.prepareStatement(
                        "SELECT day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL'")) {
            statement.setString(1, team);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBigDecimal(1)).isEqualByComparingTo(BigDecimal.valueOf(expected));
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
