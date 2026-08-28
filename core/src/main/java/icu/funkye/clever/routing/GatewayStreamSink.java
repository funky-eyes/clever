package icu.funkye.clever.routing;

import java.nio.charset.StandardCharsets;

/** Blocking facade intended for virtual-thread stream producers. */
public interface GatewayStreamSink {
    void write(byte[] chunk) throws Exception;

    default void writeUtf8(String value) throws Exception {
        write(value.getBytes(StandardCharsets.UTF_8));
    }

    boolean isOpen();
}
