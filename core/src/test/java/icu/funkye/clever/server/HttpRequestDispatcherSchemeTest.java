package icu.funkye.clever.server;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.HttpConversionUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class HttpRequestDispatcherSchemeTest {

    @Test
    void fixedHttp1SchemeIgnoresSpoofedHttp2ExtensionHeader() {
        FullHttpRequest request = request();
        request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "https");

        assertThat(HttpRequestDispatcher.effectiveRequestScheme(request, "http", false))
                .isEqualTo("http");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(request, " HTTPS ", false))
                .isEqualTo("https");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(request, "ftp", false))
                .isNull();
    }

    @Test
    void http2UsesExactlyOneSupportedPseudoSchemeTranslation() {
        FullHttpRequest request = request();
        request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "https");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(request, null, true))
                .isEqualTo("https");

        request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(request, null, true))
                .isEqualTo("http");
    }

    @Test
    void duplicateOrUnsupportedHttp2SchemeFailsClosed() {
        FullHttpRequest duplicate = request();
        duplicate.headers().add(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "https");
        duplicate.headers().add(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(duplicate, null, true))
                .isNull();

        FullHttpRequest unsupported = request();
        unsupported.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "ftp");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(unsupported, null, true))
                .isNull();

        FullHttpRequest blank = request();
        blank.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "");
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(blank, null, true))
                .isNull();

        FullHttpRequest missing = request();
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(missing, null, true))
                .isNull();
        assertThat(HttpRequestDispatcher.effectiveRequestScheme(missing, null, false))
                .isNull();
    }

    @Test
    void connectIsRejectedBeforeAuthorityOrMissingPathIsAdapted() {
        assertConnectRejected("example.internal:443");
        assertConnectRejected("");
    }

    @Test
    void sharedSchemePolicyAcceptsOnlyHttpAndHttps() {
        assertThat(RequestSchemePolicy.normalize("http")).isEqualTo("http");
        assertThat(RequestSchemePolicy.normalize(" HTTPS ")).isEqualTo("https");
        assertThat(RequestSchemePolicy.normalize(null)).isNull();
        assertThat(RequestSchemePolicy.normalize("")).isNull();
        assertThat(RequestSchemePolicy.normalize("   ")).isNull();
        assertThat(RequestSchemePolicy.normalize("ws")).isNull();
        assertThat(RequestSchemePolicy.normalize("ftp")).isNull();
    }

    @Test
    void sharedMethodPolicyRejectsOnlyConnectCaseInsensitively() {
        assertThat(RequestMethodPolicy.unsupportedConnect("CONNECT")).isTrue();
        assertThat(RequestMethodPolicy.unsupportedConnect("connect")).isTrue();
        assertThat(RequestMethodPolicy.unsupportedConnect("CoNnEcT")).isTrue();
        assertThat(RequestMethodPolicy.unsupportedConnect("GET")).isFalse();
        assertThat(RequestMethodPolicy.unsupportedConnect("CONNECT ")).isFalse();
        assertThat(RequestMethodPolicy.unsupportedConnect("")).isFalse();
        assertThat(RequestMethodPolicy.unsupportedConnect(null)).isFalse();
    }

    private static void assertConnectRejected(String requestTarget) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestDispatcher(null, null, null, "http"));
        try {
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, requestTarget));
            FullHttpResponse response = channel.readOutbound();
            assertThat(response).isNotNull();
            try {
                assertThat(response.status()).isEqualTo(HttpResponseStatus.METHOD_NOT_ALLOWED);
                assertThat(response.headers().get("content-type")).isEqualTo("application/problem+json; charset=utf-8");
                assertThat(response.content().toString(StandardCharsets.UTF_8))
                        .contains("\"code\":\"method_not_allowed\"")
                        .contains("\"status\":405");
            } finally {
                response.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static FullHttpRequest request() {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp");
    }
}
