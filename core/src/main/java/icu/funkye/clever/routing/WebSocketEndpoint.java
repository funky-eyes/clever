package icu.funkye.clever.routing;

import java.util.Objects;
import java.util.concurrent.CompletionStage;

/** A WebSocket upgrade admitted by an application before the transport commits its HTTP response. */
@FunctionalInterface
public interface WebSocketEndpoint {
    int MAX_MESSAGE_BYTES = 1024 * 1024;

    OpenResult open(GatewayRequest request, Peer client) throws Exception;

    /** Calls may run outside the transport event loop. Producers await each returned write before sending another. */
    interface Peer {
        CompletionStage<Void> text(String message);

        CompletionStage<Void> binary(byte[] message);

        void close(int status, String reason);

        boolean isOpen();
    }

    /** Nonblocking callbacks. The transport serializes messages and awaits each stage before delivering another. */
    interface Session {
        void connected();

        CompletionStage<Void> text(String message);

        CompletionStage<Void> binary(byte[] message);

        void close(int status, String reason);
    }

    record OpenResult(Session session, GatewayResponse rejection) {
        public OpenResult {
            if ((session == null) == (rejection == null))
                throw new IllegalArgumentException("Expected a session or an HTTP rejection");
            if (rejection != null && (rejection.status() < 400 || rejection.status() > 599 || rejection.streaming()))
                throw new IllegalArgumentException("Expected a buffered HTTP error response");
        }

        public static OpenResult accept(Session session) {
            return new OpenResult(Objects.requireNonNull(session), null);
        }

        public static OpenResult reject(GatewayResponse response) {
            return new OpenResult(null, Objects.requireNonNull(response));
        }
    }
}
