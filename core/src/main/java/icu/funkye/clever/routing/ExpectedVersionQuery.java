package icu.funkye.clever.routing;

import java.util.List;
import java.util.OptionalLong;

/** Optional, unambiguous optimistic concurrency precondition for management deletes. */
public final class ExpectedVersionQuery {
    private ExpectedVersionQuery() {}

    public static OptionalLong parse(GatewayRequest request) {
        List<String> values = request.queryParams().get("expected_version");
        if (values == null) return OptionalLong.empty();
        if (values.size() != 1 || !values.getFirst().matches("[0-9]{1,19}"))
            throw new IllegalArgumentException("expected_version must be a single non-negative integer");
        try {
            return OptionalLong.of(Long.parseLong(values.getFirst()));
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/routing/ExpectedVersionQuery.java:17", e);
            throw new IllegalArgumentException("expected_version must be a single non-negative integer");
        }
    }
}
