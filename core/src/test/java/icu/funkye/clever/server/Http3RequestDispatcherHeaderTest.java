package icu.funkye.clever.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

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
}
