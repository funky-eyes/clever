package icu.funkye.clever.server;

/** Transport-neutral method capabilities enforced before application routing. */
final class RequestMethodPolicy {
    private static final String CONNECT = "CONNECT";

    private RequestMethodPolicy() {}

    static boolean unsupportedConnect(String method) {
        return method != null && CONNECT.equalsIgnoreCase(method);
    }
}
