package icu.funkye.clever.server;

import io.netty.handler.codec.http.HttpMethod;

/** Transport-neutral method capabilities enforced before application routing. */
final class RequestMethodPolicy {
    private RequestMethodPolicy() {}

    static boolean unsupportedConnect(String method) {
        return method != null && HttpMethod.CONNECT.name().equalsIgnoreCase(method);
    }
}
