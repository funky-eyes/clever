package icu.funkye.clever.server;

import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class Http3RequestDispatcherHeaderTest {

    @Test
    void matchingAuthorityAndHostCollapseIntoSingleApplicationHost() {
        DefaultHttp3HeadersFrame frame = new DefaultHttp3HeadersFrame();
        frame.headers().method("POST").scheme("https").path("/mcp").authority("Example.COM");
        frame.headers().add("host", "example.com");
        frame.headers().add("x-test", "value");
        Map<String, List<String>> normalized = new LinkedHashMap<>();

        Http3RequestDispatcher.mergeRequestHeaders(normalized, frame.headers());

        assertThat(normalized.get("host")).containsExactly("Example.COM");
        assertThat(normalized.get("x-test")).containsExactly("value");
        assertThat(normalized.keySet()).noneMatch(name -> name.startsWith(":"));
    }

    @Test
    void conflictingAuthorityAndHostRemainAmbiguousForSecurityGuardRejection() {
        DefaultHttp3HeadersFrame frame = new DefaultHttp3HeadersFrame();
        frame.headers().method("POST").scheme("https").path("/mcp").authority("good.example");
        frame.headers().add("host", "evil.example");
        Map<String, List<String>> normalized = new LinkedHashMap<>();

        Http3RequestDispatcher.mergeRequestHeaders(normalized, frame.headers());

        assertThat(normalized.get("host")).containsExactly("good.example", "evil.example");
    }

    @Test
    void reservedHttp2ExtensionNamespaceCannotBeSpoofedOverHttp3() {
        DefaultHttp3HeadersFrame frame = new DefaultHttp3HeadersFrame();
        frame.headers().method("POST").scheme("https").path("/mcp").authority("good.example");
        frame.headers().add("x-http2-scheme", "http");
        frame.headers().add("x-http2-stream-id", "99");
        frame.headers().add("x-http2-future-metadata", "spoofed");
        frame.headers().add("x-test", "visible");
        Map<String, List<String>> normalized = new LinkedHashMap<>();

        Http3RequestDispatcher.mergeRequestHeaders(normalized, frame.headers());

        assertThat(normalized).doesNotContainKeys("x-http2-scheme", "x-http2-stream-id", "x-http2-future-metadata");
        assertThat(normalized.get("x-test")).containsExactly("visible");
    }

    @Test
    void trailingHeadersCannotInjectAuthenticationOrRepresentationMetadata() {
        DefaultHttp3HeadersFrame initial = new DefaultHttp3HeadersFrame();
        initial.headers()
                .method("POST")
                .scheme("https")
                .path("/appbridge/sessions")
                .authority("good.example");
        Map<String, List<String>> normalized = new LinkedHashMap<>();

        boolean initialAccepted =
                Http3RequestDispatcher.mergeInitialRequestHeaders(normalized, initial.headers(), false);

        DefaultHttp3HeadersFrame trailers = new DefaultHttp3HeadersFrame();
        trailers.headers().add("authorization", "Bearer trailer-token");
        trailers.headers().add("content-type", "application/json");
        trailers.headers().add("mcp-session-id", "trailer-session");
        trailers.headers().add("host", "evil.example");
        trailers.headers().add("x-http2-scheme", "http");

        boolean trailersAccepted =
                Http3RequestDispatcher.mergeInitialRequestHeaders(normalized, trailers.headers(), initialAccepted);

        assertThat(initialAccepted).isTrue();
        assertThat(trailersAccepted).isFalse();
        assertThat(normalized.get("host")).containsExactly("good.example");
        assertThat(normalized).doesNotContainKeys("authorization", "content-type", "mcp-session-id", "x-http2-scheme");
    }
}
