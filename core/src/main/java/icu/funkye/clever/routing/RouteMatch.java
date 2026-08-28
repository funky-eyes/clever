package icu.funkye.clever.routing;

import java.util.Map;

public record RouteMatch(GatewayHandler handler, Map<String, String> pathParams) {
    public RouteMatch {
        pathParams = Map.copyOf(pathParams);
    }
}
