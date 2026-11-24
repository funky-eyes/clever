package icu.funkye.clever.plugins;

import tools.jackson.databind.node.ObjectNode;

public record HttpPreRequestContext(String path, String method, ObjectNode headers, String clientHost, int clientPort) {
    public HttpPreRequestContext {
        if (path == null) path = "/";
        if (method == null) method = "";
        headers = headers == null
                ? tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                : headers.deepCopy();
        clientHost = clientHost == null ? "" : clientHost;
    }

    @Override
    public ObjectNode headers() {
        return headers.deepCopy();
    }
}
