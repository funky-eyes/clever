package icu.funkye.clever.localcatalog;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalH2UpstreamFixtureTest {
    @Test
    void rejectedTlsHandshakeIsCountedWithoutLoggingItsException() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger("io.netty.channel.DefaultChannelPipeline");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var server = new ExperimentalH2UpstreamFixture()) {
            SSLContext rejecting = SSLContext.getInstance("TLS");
            rejecting.init(
                    null,
                    new TrustManager[] {
                        new X509TrustManager() {
                            @Override
                            public void checkClientTrusted(X509Certificate[] chain, String authType)
                                    throws CertificateException {
                                throw new CertificateException("fixture-rejection-marker");
                            }

                            @Override
                            public void checkServerTrusted(X509Certificate[] chain, String authType)
                                    throws CertificateException {
                                throw new CertificateException("fixture-rejection-marker");
                            }

                            @Override
                            public X509Certificate[] getAcceptedIssuers() {
                                return new X509Certificate[0];
                            }
                        }
                    },
                    null);
            try (var socket = (SSLSocket) rejecting.getSocketFactory().createSocket("localhost", server.port())) {
                socket.setSoTimeout(5000);
                var params = socket.getSSLParameters();
                params.setApplicationProtocols(new String[] {"h2"});
                socket.setSSLParameters(params);
                assertThatThrownBy(socket::startHandshake).isInstanceOf(SSLException.class);
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (server.handshakeFailures() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(server.handshakeFailures()).isEqualTo(1);
            assertThat(server.requests()).isZero();
            assertThat(appender.list)
                    .noneMatch(event -> event.getFormattedMessage().contains("exceptionCaught() event"));
            assertThat(appender.list)
                    .noneMatch(event -> event.getFormattedMessage().contains("fixture-rejection-marker"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void closeIsIdempotentWithHeldStreams() throws Exception {
        var server = new ExperimentalH2UpstreamFixture();
        try (var client = HttpClient.newBuilder()
                .sslContext(server.trustedContext())
                .version(HttpClient.Version.HTTP_2)
                .build()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var request = HttpRequest.newBuilder(URI.create("https://" + server.authority() + "/"))
                    .POST(HttpRequest.BodyPublishers.ofString("payload"))
                    .build();
            var call = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            server.awaitRequests(1, Duration.ofSeconds(5));
            server.close();
            server.close();
            try {
                call.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException expected) {
                // Closing the peer may race with release of the held response.
            }
            assertThat(call).isDone();
        } finally {
            server.close();
        }
    }

    @Test
    void holdsSeveralCompleteStreamsOnOneTlsConnection() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture();
                var client = HttpClient.newBuilder()
                        .sslContext(server.trustedContext())
                        .version(HttpClient.Version.HTTP_2)
                        .build()) {
            var request = HttpRequest.newBuilder(URI.create("https://" + server.authority() + "/"))
                    .POST(HttpRequest.BodyPublishers.ofString("payload"))
                    .build();
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString())
                            .version())
                    .isEqualTo(HttpClient.Version.HTTP_2);
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var calls = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < 3; i++) calls.add(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
            server.awaitRequests(4, Duration.ofSeconds(5));
            assertThat(server.connections()).isEqualTo(1);
            assertThat(server.streams()).isEqualTo(4);
            assertThat(calls).allMatch(call -> !call.isDone());
            server.releaseHeld();
            for (var call : calls)
                assertThat(call.get(5, TimeUnit.SECONDS).body()).isEqualTo("{\"ok\":true}");
            assertThat(server.streamIds()).doesNotHaveDuplicates();
        }
    }

    @Test
    void tlsAlpnDeliversEachRequestedWireFrameAndCountsStream() throws Exception {
        for (var mode : ExperimentalH2UpstreamFixture.Mode.values()) {
            if (mode == ExperimentalH2UpstreamFixture.Mode.HOLD) continue;
            try (var server = new ExperimentalH2UpstreamFixture();
                    var socket = (SSLSocket)
                            server.trustedContext().getSocketFactory().createSocket("localhost", server.port())) {
                server.mode(mode);
                socket.setSoTimeout(5000);
                SSLParameters params = socket.getSSLParameters();
                params.setApplicationProtocols(new String[] {"h2"});
                params.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(params);
                socket.startHandshake();
                assertThat(socket.getApplicationProtocol()).isEqualTo("h2");
                var out = new DataOutputStream(socket.getOutputStream());
                out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                writeFrame(out, 4, 0, 0, new byte[0]);
                // HPACK static indexed fields: GET, https, /; literal authority "localhost".
                writeFrame(out, 1, 5, 1, new byte[] {
                    (byte) 0x82, (byte) 0x87, (byte) 0x84, 0x01, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
                });
                out.flush();
                var in = new DataInputStream(socket.getInputStream());
                int wanted =
                        switch (mode) {
                            case NORMAL -> 1;
                            case RESET -> 3;
                            case GOAWAY_ACKNOWLEDGED, GOAWAY_ACKNOWLEDGED_RESPOND, GOAWAY_UNPROCESSED -> 7;
                            default -> throw new IllegalStateException();
                        };
                Frame found = null;
                for (int i = 0; i < 15; i++) {
                    Frame frame = readFrame(in);
                    if (frame.type == wanted && (wanted == 7 || frame.stream == 1)) {
                        found = frame;
                        break;
                    }
                }
                assertThat(found).isNotNull();
                if (mode == ExperimentalH2UpstreamFixture.Mode.RESET) {
                    assertThat(intAt(found.payload, 0)).isEqualTo(7); // REFUSED_STREAM
                }
                if (mode == ExperimentalH2UpstreamFixture.Mode.GOAWAY_ACKNOWLEDGED
                        || mode == ExperimentalH2UpstreamFixture.Mode.GOAWAY_ACKNOWLEDGED_RESPOND) {
                    assertThat(intAt(found.payload, 0)).isEqualTo(1);
                }
                if (mode == ExperimentalH2UpstreamFixture.Mode.GOAWAY_ACKNOWLEDGED_RESPOND) {
                    Frame response = null;
                    for (int i = 0; i < 15; i++) {
                        Frame frame = readFrame(in);
                        if (frame.type == 0 && frame.stream == 1) {
                            response = frame;
                            break;
                        }
                    }
                    assertThat(response).isNotNull();
                    assertThat(new String(response.payload, StandardCharsets.UTF_8))
                            .isEqualTo("{\"ok\":true}");
                }
                if (mode == ExperimentalH2UpstreamFixture.Mode.GOAWAY_UNPROCESSED) {
                    assertThat(intAt(found.payload, 0)).isZero();
                }
                server.awaitRequests(1, Duration.ofSeconds(3));
                assertThat(server.connections()).isEqualTo(1);
                assertThat(server.negotiatedH2()).isEqualTo(1);
                assertThat(server.streams()).isEqualTo(1);
                assertThat(server.streamIds()).containsExactly(1);
            }
        }
    }

    private static void writeFrame(DataOutputStream out, int type, int flags, int stream, byte[] payload)
            throws Exception {
        out.writeByte(payload.length >>> 16);
        out.writeByte(payload.length >>> 8);
        out.writeByte(payload.length);
        out.writeByte(type);
        out.writeByte(flags);
        out.writeInt(stream);
        out.write(payload);
    }

    private static Frame readFrame(DataInputStream in) throws Exception {
        int length = in.readUnsignedByte() << 16 | in.readUnsignedByte() << 8 | in.readUnsignedByte();
        int type = in.readUnsignedByte();
        in.readUnsignedByte();
        int stream = in.readInt() & 0x7fffffff;
        return new Frame(type, stream, in.readNBytes(length));
    }

    private static int intAt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) << 24
                | (bytes[offset + 1] & 0xff) << 16
                | (bytes[offset + 2] & 0xff) << 8
                | bytes[offset + 3] & 0xff;
    }

    private record Frame(int type, int stream, byte[] payload) {}
}
