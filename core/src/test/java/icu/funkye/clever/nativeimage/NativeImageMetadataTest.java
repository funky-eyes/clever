package icu.funkye.clever.nativeimage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void postgresqlOptionalDriverConfigurationLookupIsRegistered() throws IOException {
        JsonNode metadata = new ObjectMapper().readTree(resourceAt(
                "META-INF/native-image/org.postgresql/postgresql/reachability-metadata.json"));
        assertEquals(1, metadata.path("resources").size());
        assertEquals("org/postgresql/driverconfig.properties",
                metadata.path("resources").get(0).path("glob").asText());
    }

    @Test
    void nettyQuicServerCallbacksAreAvailableToTheHandlerMask() throws Exception {
        JsonNode metadata = new ObjectMapper().readTree(resourceAt(
                "META-INF/native-image/io.netty/netty-codec-classes-quic/reachability-metadata.json"));
        JsonNode entry = metadata.path("reflection").get(0);
        assertEquals(1, metadata.path("reflection").size());
        assertEquals("io.netty.handler.codec.quic.QuicheQuicServerCodec", entry.path("type").asText());
        assertTrue(entry.path("allPublicMethods").asBoolean());
        Class<?> serverCodec = Class.forName(entry.path("type").asText(), false, getClass().getClassLoader());
        assertEquals("io.netty.handler.codec.quic.QuicheQuicCodec",
                serverCodec.getMethod("channelRead", io.netty.channel.ChannelHandlerContext.class, Object.class)
                        .getDeclaringClass().getName());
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

    @Test
    void logbackEncoderMissingValueOfLookupHasOnlyScopedTypeMetadata() throws IOException {
        String metadata = resourceAt(
                "META-INF/native-image/ch.qos.logback/logback-core/reachability-metadata.json");
        JsonNode entries = new ObjectMapper().readTree(metadata).path("reflection");
        assertEquals(1, entries.size());
        JsonNode encoder = entries.get(0);
        assertEquals("ch.qos.logback.core.encoder.Encoder", encoder.path("type").asText());
        assertEquals("ch.qos.logback.core.joran.util.StringToObjectConverter",
                encoder.path("condition").path("typeReached").asText());
        assertEquals(2, encoder.size(), "only type and condition; do not register nonexistent methods");
        assertFalse(encoder.has("allPublicMethods"));
        assertFalse(encoder.has("methods"));
    }

    private String resource(String name) throws IOException {
        return resourceAt(ROOT + name);
    }

    private String resourceAt(String path) throws IOException {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(path)) {
            assertNotNull(input, path);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
