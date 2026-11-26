package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;

import java.util.Map;

/** Late-materializes request-scoped upstream credentials without exposing them to plugins or registry records. */
@FunctionalInterface
public interface PerUserCredentialProvider {
    Map<String, String> resolve(GatewayRecord gateway, Principal principal) throws Exception;

    enum Disabled implements PerUserCredentialProvider {
        INSTANCE;

        @Override
        public Map<String, String> resolve(GatewayRecord gateway, Principal principal) {
            return Map.of();
        }
    }

    static PerUserCredentialProvider disabled() {
        return Disabled.INSTANCE;
    }
}
