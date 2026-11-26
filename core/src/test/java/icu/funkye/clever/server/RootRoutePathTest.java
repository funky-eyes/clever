package icu.funkye.clever.server;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RootRoutePathTest {
    @Test
    void encodedRootPathRetainsTrailingSlashAndEncodedCharacters() {
        Router router = new Router();
        router.get("/roots/{*root_uri}", request -> GatewayResponse.empty(200));
        var path = RequestTargetParser.parse("/roots/https%3A%2F%2Fexample.com%2Fa%2520b%2F/");
        var match = router.lookup("GET", path.path());
        assertThat(match).isNotNull();
        assertThat(match.pathParams()).containsEntry("root_uri", "https://example.com/a%20b/");
    }
}
