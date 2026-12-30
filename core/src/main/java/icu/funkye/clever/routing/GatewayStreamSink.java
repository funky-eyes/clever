package icu.funkye.clever.routing;

import java.nio.charset.StandardCharsets;

/** Blocking facade intended for virtual-thread stream producers. */
public interface GatewayStreamSink {
    void write(byte[] chunk) throws Exception;

    /**
     * Transfers an exclusively owned frame with the same backpressure as {@link #write}.
     * The producer must never modify or reuse the bytes, even if interrupted during delivery.
     * Sinks that do not take ownership can keep using their ordinary write path.
     */
    default void writeOwned(byte[] chunk) throws Exception {
        write(chunk);
    }

    default void writeUtf8(String value) throws Exception {
        write(value.getBytes(StandardCharsets.UTF_8));
    }

    boolean isOpen();
}
