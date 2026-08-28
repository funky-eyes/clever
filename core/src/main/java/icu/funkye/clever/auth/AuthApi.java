package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

/** Local interactive login. Successful login issues token_use=session, never an API catalog token. */
public final class AuthApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final IdentityStore identities;
    private final LocalJwtService jwt;
    private final long sessionTtlSeconds;

    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config) {
        this.identities = identities;
        this.jwt = jwt;
        this.sessionTtlSeconds = config.sessionTtl().toSeconds();
    }

    public void register(Router router) {
        router.post("/auth/login", this::login);
    }

    private GatewayResponse login(GatewayRequest request) {
        if (!jwt.configured()) return error(503, "CLEVER_JWT_SECRET is required before interactive sessions can be issued");
        char[] password = null;
        try {
            Credentials credentials = credentials(request);
            password = credentials.password().toCharArray();
            UserRecord user = identities.findUserByLogin(credentials.login()).orElse(null);
            if (user == null || !user.enabled() || user.passwordHash() == null
                    || !PasswordHasher.verify(password, user.passwordHash())) {
                return unauthorized("Invalid credentials");
            }
            long now = Instant.now().getEpochSecond();
            long expires = Math.addExact(now, sessionTtlSeconds);
            String accessToken = jwt.issueSessionToken(user.id(), null, now, expires);
            ObjectNode body = JSON.createObjectNode();
            body.put("access_token", accessToken);
            body.put("token_type", "bearer");
            body.put("token_use", "session");
            body.put("expires_in", sessionTtlSeconds);
            return GatewayResponse.json(200, body.toString());
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "Authentication service unavailable");
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    private static Credentials credentials(GatewayRequest request) throws Exception {
        String authorization = request.header("authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            byte[] decoded;
            try { decoded = Base64.getDecoder().decode(authorization.substring(6).trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("Malformed Basic credentials"); }
            String pair = new String(decoded, StandardCharsets.UTF_8);
            int colon = pair.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("Malformed Basic credentials");
            return new Credentials(pair.substring(0, colon), pair.substring(colon + 1));
        }
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON credentials or Basic authentication required");
        JsonNode login = body.has("username") ? body.get("username") : body.get("login");
        JsonNode password = body.get("password");
        if (login == null || !login.isTextual() || login.asText().isBlank()
                || password == null || !password.isTextual() || password.asText().isEmpty()) {
            throw new IllegalArgumentException("username/login and password are required");
        }
        return new Credentials(login.asText(), password.asText());
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(401, Map.of("content-type", "application/json; charset=utf-8",
                "www-authenticate", "Basic realm=\"clever\", Bearer realm=\"clever\""), errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status, new String(errorBytes(message), StandardCharsets.UTF_8));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode().put("detail", message).toString().getBytes(StandardCharsets.UTF_8);
    }

    private record Credentials(String login, String password) {}
}
