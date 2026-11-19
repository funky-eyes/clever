package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.ObjectNode;

public record HttpPostRequestContext(
        String path,
        String method,
        ObjectNode headers,
        String clientHost,
        int clientPort,
        ObjectNode responseHeaders,
        int statusCode) {
    public HttpPostRequestContext {
        if (path == null) path = "/";
        if (method == null) method = "";
        headers = headers == null
                ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                : headers.deepCopy();
        responseHeaders = responseHeaders == null
                ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                : responseHeaders.deepCopy();
        clientHost = clientHost == null ? "" : clientHost;
    }

    @Override
    public ObjectNode headers() {
        return headers.deepCopy();
    }

    @Override
    public ObjectNode responseHeaders() {
        return responseHeaders.deepCopy();
    }
}
