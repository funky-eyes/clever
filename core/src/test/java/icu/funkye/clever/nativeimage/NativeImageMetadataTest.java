package icu.funkye.clever.nativeimage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class NativeImageMetadataTest {

    private static final String ROOT = "META-INF/native-image/icu.funkye/clever/";

    @Test
    void jdbcProxyInterfacesAreExplicitlyRegistered() throws IOException {
        String metadata = resource("reachability-metadata.json");
        assertTrue(metadata.contains("java.sql.Connection"));
        assertTrue(metadata.contains("java.sql.Statement"));
        assertTrue(metadata.contains("java.sql.PreparedStatement"));
        assertTrue(metadata.contains("java.sql.CallableStatement"));
    }

    @Test
    void h2SecureRandomProviderConstructorIsRegisteredForNativeRuntime() throws IOException {
        String metadata = resource("reachability-metadata.json");
        assertTrue(metadata.contains("sun.security.provider.SecureRandom"));
        assertTrue(metadata.contains("org.h2.util.MathUtils"));
        assertTrue(metadata.contains("allPublicConstructors"));
    }

    @Test
    void runtimeResourcesNeededByClosedWorldBuildAreRegistered() throws IOException {
        String metadata = resource("reachability-metadata.json");
        assertTrue(metadata.contains("META-INF/services/**"));
        assertFalse(metadata.contains("**/**.sql"));
        assertTrue(metadata.contains("logback-test.scmo"));
        assertTrue(metadata.contains("logback.scmo"));
        assertTrue(metadata.contains("logback-test.xml"));
        assertTrue(metadata.contains("logback.xml"));
        assertTrue(metadata.contains("static/**"));
    }

    @Test
    void nettyQuicInheritedJniLookupIsExplicitlyRegistered() throws IOException {
        String metadata = resource("jni-config.json");
        assertTrue(metadata.contains("java.net.InetAddress"));
        assertTrue(metadata.contains("java.net.Inet4Address"));
        assertTrue(metadata.contains("getByAddress"));
        assertTrue(metadata.contains("byte[]"));
    }

    @Test
    void outboundUrlProtocolsAreEnabled() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--enable-url-protocols=http,https"));
    }

    @Test
    void nettyIsInitializedAtRuntime() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--initialize-at-run-time=io.netty"));
        assertTrue(properties.contains("--initialize-at-run-time=io.grpc.netty.shaded.io.netty"));
    }

    private String resource(String name) throws IOException {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(ROOT + name)) {
            assertNotNull(input, ROOT + name);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
