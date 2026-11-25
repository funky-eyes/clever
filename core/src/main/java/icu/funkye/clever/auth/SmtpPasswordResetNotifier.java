package icu.funkye.clever.auth;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/** Minimal JDK-only SMTP client so password recovery remains GraalVM-friendly and adds no reflective mail stack. */
public final class SmtpPasswordResetNotifier implements PasswordResetNotifier {
    private final PasswordResetSettings.Smtp settings;

    public SmtpPasswordResetNotifier(PasswordResetSettings.Smtp settings) {
        if (settings == null) throw new IllegalArgumentException("SMTP settings are required");
        this.settings = settings;
    }

    @Override
    public void send(String email, String displayName, String rawToken, Instant expiresAt) throws Exception {
        if (!settings.enabled()) return;
        PasswordResetSettings.validateMailbox(email, "recipient email");
        if (rawToken == null || !rawToken.matches("[A-Za-z0-9_-]{32,128}"))
            throw new IllegalArgumentException("reset token is invalid");
        String link = settings.resetUrl(rawToken);
        int timeoutMs = Math.toIntExact(settings.timeout().toMillis());
        Socket socket = settings.ssl() ? SSLSocketFactory.getDefault().createSocket() : new Socket();
        try {
            socket.connect(new InetSocketAddress(settings.host(), settings.port()), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            if (socket instanceof SSLSocket ssl) ssl.startHandshake();
            Session session = new Session(socket);
            session.expect(220);
            session.command("EHLO clever", 250);
            if (settings.startTls()) {
                session.command("STARTTLS", 220);
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(socket, settings.host(), settings.port(), true);
                tls.setSoTimeout(timeoutMs);
                tls.startHandshake();
                socket = tls;
                session = new Session(socket);
                session.command("EHLO clever", 250);
            }
            if (settings.authenticated()) {
                String credential = "\0" + settings.username() + "\0" + settings.password();
                String encoded = Base64.getEncoder().encodeToString(credential.getBytes(StandardCharsets.UTF_8));
                session.command("AUTH PLAIN " + encoded, 235);
            }
            session.command("MAIL FROM:<" + settings.fromEmail() + ">", 250);
            session.command("RCPT TO:<" + email + ">", 250, 251);
            session.command("DATA", 354);
            String recipientName =
                    displayName == null || displayName.isBlank() || hasCtl(displayName) ? "there" : displayName.trim();
            String body = "Hello " + recipientName + ",\r\n\r\n"
                    + "A password reset was requested for your Clever account.\r\n"
                    + "Open this one-time link before " + expiresAt + ":\r\n\r\n"
                    + link + "\r\n\r\n"
                    + "If you did not request this, you can ignore this message.\r\n";
            session.data("From: " + settings.fromName() + " <" + settings.fromEmail() + ">\r\n"
                    + "To: <" + email + ">\r\n"
                    + "Subject: Clever password reset\r\n"
                    + "MIME-Version: 1.0\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\n"
                    + "Content-Transfer-Encoding: 8bit\r\n"
                    + "\r\n" + body);
            try {
                session.command("QUIT", 221);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/SmtpPasswordResetNotifier.java:74", ignored);
            }
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/SmtpPasswordResetNotifier.java:81", ignored);
            }
        }
    }

    private static boolean hasCtl(String value) {
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7f) return true;
        return false;
    }

    private static final class Session {
        private final BufferedReader in;
        private final BufferedWriter out;

        Session(Socket socket) throws Exception {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }

        void command(String command, int... expected) throws Exception {
            out.write(command);
            out.write("\r\n");
            out.flush();
            Response response = response();
            for (int code : expected) if (response.code == code) return;
            throw new java.io.IOException("SMTP command failed with status " + response.code);
        }

        void data(String content) throws Exception {
            for (String line : content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                if (line.startsWith(".")) out.write('.');
                out.write(line);
                out.write("\r\n");
            }
            out.write(".\r\n");
            out.flush();
            Response response = response();
            if (response.code != 250) throw new java.io.IOException("SMTP DATA failed with status " + response.code);
        }

        void expect(int expected) throws Exception {
            Response response = response();
            if (response.code != expected)
                throw new java.io.IOException("SMTP greeting failed with status " + response.code);
        }

        private Response response() throws Exception {
            String line = in.readLine();
            if (line == null || line.length() < 3) throw new java.io.IOException("Invalid SMTP response");
            int code;
            try {
                code = Integer.parseInt(line.substring(0, 3));
            } catch (NumberFormatException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/SmtpPasswordResetNotifier.java:135", e);
                throw new java.io.IOException("Invalid SMTP response", e);
            }
            while (line.length() > 3 && line.charAt(3) == '-') {
                line = in.readLine();
                if (line == null) throw new java.io.IOException("Truncated SMTP response");
            }
            return new Response(code);
        }
    }

    private record Response(int code) {}
}
