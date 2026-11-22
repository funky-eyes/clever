package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TcpTlsConfigurationTest {
    @Test
    void explicitCleartextTcpRetainsTlsCredentialsForHttp3() throws Exception {
        Path cert = Path.of(getClass()
                .getResource("/icu/funkye/clever/localcatalog/tls/loopback-cert.pem")
                .toURI());
        Path key = Path.of(getClass()
                .getResource("/icu/funkye/clever/localcatalog/tls/loopback-key.pem")
                .toURI());
        CleverConfig clear = copyWith(Map.of(
                "tlsCert",
                Optional.of(cert),
                "tlsKey",
                Optional.of(key),
                "tcpTlsEnabled",
                false,
                "http3Enabled",
                true));
        assertThat(clear.tlsEnabled()).isTrue();
        assertThat(clear.tcpTlsEnabled()).isFalse();
        assertThat(TlsContexts.tcp(clear)).isNull();

        CleverConfig tls =
                copyWith(Map.of("tlsCert", Optional.of(cert), "tlsKey", Optional.of(key), "tcpTlsEnabled", true));
        var context = TlsContexts.tcp(tls);
        assertThat(context).isNotNull();
        ReferenceCountUtil.release(context);
    }

    @Test
    void enablingTcpTlsWithoutBothCredentialsFailsClosed() {
        assertThatThrownBy(() -> copyWith(
                        Map.of("tlsCert", Optional.empty(), "tlsKey", Optional.empty(), "tcpTlsEnabled", true)))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("TCP TLS requires CLEVER_TLS_CERT and CLEVER_TLS_KEY");
    }

    @Test
    void legacyConstructorKeepsCertificateDrivenTcpTlsDefault() throws Exception {
        CleverConfig base = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length - 1];
        Object[] values = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "tlsCert" -> Optional.of(Path.of("test-cert.pem"));
                case "tlsKey" -> Optional.of(Path.of("test-key.pem"));
                default -> components[i].getAccessor().invoke(base);
            };
        }
        CleverConfig legacy = CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
        assertThat(legacy.tcpTlsEnabled()).isTrue();
    }

    private static CleverConfig copyWith(Map<String, Object> overrides) throws Exception {
        CleverConfig base = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = overrides.containsKey(components[i].getName())
                    ? overrides.get(components[i].getName())
                    : components[i].getAccessor().invoke(base);
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
