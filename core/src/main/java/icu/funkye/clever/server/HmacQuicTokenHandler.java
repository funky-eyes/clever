package icu.funkye.clever.server;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.quic.Quic;
import io.netty.handler.codec.quic.QuicTokenHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

/**
 * Stateless QUIC Retry token handler.
 *
 * <p>The token authenticates issue time, source address/port and original DCID using
 * HMAC-SHA-256. No server-side session state or Redis is required. Replicas should
 * share CLEVER_QUIC_TOKEN_SECRET so Retry packets remain valid across an L4 QUIC load balancer.</p>
 */
final class HmacQuicTokenHandler implements QuicTokenHandler {
    private static final Logger LOG = LoggerFactory.getLogger(HmacQuicTokenHandler.class);
    private static final int VERSION = 1;
    private static final int TAG_BYTES = 16;
    private static final int HEADER_BYTES = 1 + Long.BYTES + TAG_BYTES;
    private static final int MAX_TOKEN_LENGTH = HEADER_BYTES + Quic.MAX_CONN_ID_LEN;
    private static final String HMAC = "HmacSHA256";

    private final byte[] secret;
    private final long ttlSeconds;
    private final Clock clock;

    private HmacQuicTokenHandler(byte[] secret, Duration ttl, Clock clock) {
        if (secret.length < 32) throw new IllegalArgumentException("QUIC token secret must be at least 256 bits");
        this.secret = secret.clone();
        this.ttlSeconds = Math.max(1, ttl.toSeconds());
        this.clock = clock;
        Quic.ensureAvailability();
    }

    static HmacQuicTokenHandler create(String configuredSecret, Duration ttl) {
        byte[] secret;
        if (configuredSecret == null || configuredSecret.isBlank()) {
            secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            LOG.warn("CLEVER_QUIC_TOKEN_SECRET is not configured; using an ephemeral address-validation key. "
                    + "Set the same Base64 secret on all replicas for horizontally scaled HTTP/3.");
        } else {
            try {
                secret = Base64.getDecoder().decode(configuredSecret);
            } catch (IllegalArgumentException standardFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/HmacQuicTokenHandler.java:58", standardFailure);
                try {
                    secret = Base64.getUrlDecoder().decode(configuredSecret);
                } catch (IllegalArgumentException urlFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/server/HmacQuicTokenHandler.java:63", urlFailure);
                    throw new IllegalArgumentException("CLEVER_QUIC_TOKEN_SECRET must be Base64/Base64URL", urlFailure);
                }
            }
        }
        return new HmacQuicTokenHandler(secret, ttl, Clock.systemUTC());
    }

    @Override
    public boolean writeToken(ByteBuf out, ByteBuf dcid, InetSocketAddress address) {
        long issuedAt = clock.instant().getEpochSecond();
        byte[] connectionId = new byte[dcid.readableBytes()];
        dcid.getBytes(dcid.readerIndex(), connectionId);
        byte[] tag = tag(issuedAt, address, connectionId);
        out.writeByte(VERSION);
        out.writeLong(issuedAt);
        out.writeBytes(tag, 0, TAG_BYTES);
        out.writeBytes(connectionId);
        return true;
    }

    @Override
    public int validateToken(ByteBuf token, InetSocketAddress address) {
        if (token.readableBytes() <= HEADER_BYTES || token.readableBytes() > MAX_TOKEN_LENGTH) return -1;
        int base = token.readerIndex();
        if (token.getUnsignedByte(base) != VERSION) return -1;
        long issuedAt = token.getLong(base + 1);
        long now = clock.instant().getEpochSecond();
        if (issuedAt > now + 5 || now - issuedAt > ttlSeconds) return -1;

        int connectionIdLength = token.readableBytes() - HEADER_BYTES;
        byte[] connectionId = new byte[connectionIdLength];
        token.getBytes(base + HEADER_BYTES, connectionId);
        byte[] expected = tag(issuedAt, address, connectionId);
        byte[] actual = new byte[TAG_BYTES];
        token.getBytes(base + 1 + Long.BYTES, actual);
        byte[] truncatedExpected = new byte[TAG_BYTES];
        System.arraycopy(expected, 0, truncatedExpected, 0, TAG_BYTES);
        return MessageDigest.isEqual(actual, truncatedExpected) ? HEADER_BYTES : -1;
    }

    @Override
    public int maxTokenLength() {
        return MAX_TOKEN_LENGTH;
    }

    private byte[] tag(long issuedAt, InetSocketAddress address, byte[] connectionId) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            mac.update((byte) VERSION);
            mac.update(ByteBuffer.allocate(Long.BYTES).putLong(issuedAt).array());
            if (address.getAddress() != null) {
                mac.update(address.getAddress().getAddress());
            } else {
                mac.update(address.getHostString().getBytes(StandardCharsets.UTF_8));
            }
            mac.update(
                    ByteBuffer.allocate(Integer.BYTES).putInt(address.getPort()).array());
            mac.update(connectionId);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/server/HmacQuicTokenHandler.java:126", e);
            throw new IllegalStateException("HMAC-SHA-256 unavailable", e);
        }
    }
}
