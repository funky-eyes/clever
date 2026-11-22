package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;

final class TlsContexts {
    private TlsContexts() {}

    static SslContext tcp(CleverConfig config) throws Exception {
        if (!config.tcpTlsEnabled()) return null;
        SslProvider provider = OpenSsl.isAvailable() ? SslProvider.OPENSSL : SslProvider.JDK;
        return SslContextBuilder.forServer(
                        config.tlsCert().orElseThrow().toFile(),
                        config.tlsKey().orElseThrow().toFile())
                .sslProvider(provider)
                .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                .applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        ApplicationProtocolNames.HTTP_2,
                        ApplicationProtocolNames.HTTP_1_1))
                .build();
    }

    static QuicSslContext quic(CleverConfig config) throws Exception {
        return QuicSslContextBuilder.forServer(
                        config.tlsKey().orElseThrow().toFile(),
                        null,
                        config.tlsCert().orElseThrow().toFile())
                .applicationProtocols(Http3.supportedApplicationProtocols())
                .build();
    }
}
