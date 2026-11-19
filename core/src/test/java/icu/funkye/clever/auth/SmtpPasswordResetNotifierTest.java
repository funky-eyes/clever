package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

class SmtpPasswordResetNotifierTest {
    @Test
    void disabledNotifierDoesNotOpenNetworkConnection() throws Exception {
        var settings = new PasswordResetSettings.Smtp(
                false, "127.0.0.1", 1, null, null, null, "Clever", false, false, Duration.ofMillis(100), null);
        new SmtpPasswordResetNotifier(settings).send("user@example.com", "User", "A".repeat(43), Instant.now());
    }

    @Test
    void plainSmtpDeliveryUsesFixedHeadersAndOneTimeResetUrl() throws Exception {
        List<String> transcript = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> {
                try (var socket = server.accept();
                        var in = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                        var out = new BufferedWriter(
                                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                    reply(out, "220 test");
                    boolean data = false;
                    String line;
                    while ((line = in.readLine()) != null) {
                        transcript.add(line);
                        if (data) {
                            if (line.equals(".")) {
                                data = false;
                                reply(out, "250 queued");
                            }
                            continue;
                        }
                        if (line.startsWith("EHLO")) reply(out, "250 ok");
                        else if (line.startsWith("MAIL FROM")) reply(out, "250 ok");
                        else if (line.startsWith("RCPT TO")) reply(out, "250 ok");
                        else if (line.equals("DATA")) {
                            data = true;
                            reply(out, "354 go");
                        } else if (line.equals("QUIT")) {
                            reply(out, "221 bye");
                            break;
                        }
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            });
            var settings = new PasswordResetSettings.Smtp(
                    true,
                    "127.0.0.1",
                    server.getLocalPort(),
                    null,
                    null,
                    "noreply@example.com",
                    "Clever",
                    false,
                    false,
                    Duration.ofSeconds(2),
                    URI.create("https://ui.example.com"));
            String token = "A".repeat(43);
            new SmtpPasswordResetNotifier(settings)
                    .send("user@example.com", "User", token, Instant.parse("2030-01-01T00:00:00Z"));
            done.await();
            assertThat(transcript).contains("RCPT TO:<user@example.com>");
            assertThat(transcript).anyMatch(v -> v.equals("https://ui.example.com/reset-password/" + token));
            assertThat(transcript).noneMatch(v -> v.toLowerCase().startsWith("bcc:"));
        }
    }

    private static void reply(BufferedWriter out, String line) throws Exception {
        out.write(line);
        out.write("\r\n");
        out.flush();
    }
}
