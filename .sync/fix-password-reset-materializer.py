from pathlib import Path

BASE = Path('.')

def read(path): return (BASE / path).read_text(encoding='utf-8')
def write(path, content): (BASE / path).write_text(content, encoding='utf-8')
def replace_once(path, old, new):
    text = read(path)
    if text.count(old) != 1:
        raise SystemExit(f'anchor mismatch in {path}: count={text.count(old)} for {old[:100]!r}')
    write(path, text.replace(old, new, 1))

# Utility is intentionally public because JDBC portability tests and future admin recovery use the same fingerprint contract.
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordResetService.java',
'''    static String fingerprint(String value) {
''',
'''    public static String fingerprint(String value) {
''')

# Fail service/database faults as generic 500 after the timing floor instead of pretending an outage means
# "unknown account". Enumeration resistance comes from the public response contract, not error swallowing.
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordResetService.java',
'''            UserRecord user;
            try {
                user = identities.findUserByLogin(normalized)
                        .filter(candidate -> candidate.enabled()
                                && candidate.email() != null && normalized.equals(candidate.email().trim().toLowerCase(Locale.ROOT))
                                && candidate.passwordHash() != null && !candidate.passwordHash().isBlank())
                        .orElse(null);
            } catch (Exception ambiguousOrUnavailable) {
                // Lookup ambiguity must not reveal which account identifiers exist. Real store failures still surface
                // after the common timing floor, while ambiguous logins are treated as non-deliverable.
                if (ambiguousOrUnavailable instanceof java.sql.SQLException) user = null;
                else throw ambiguousOrUnavailable;
            }
''',
'''            UserRecord user = identities.findUserByLogin(normalized)
                    .filter(candidate -> candidate.enabled()
                            && candidate.email() != null && normalized.equals(candidate.email().trim().toLowerCase(Locale.ROOT))
                            && candidate.passwordHash() != null && !candidate.passwordHash().isBlank())
                    .orElse(null);
''')

# First request owns the first slot. A concurrent loser that observes the inserted row must go through the normal
# lock/check/increment path. Without this flag rateLimit=1 rejected the very first legitimate request.
p = 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java'
replace_once(p,
'''                Rate rate = lockRate(c, identifierHash);
                if (rate == null) {
''',
'''                Rate rate = lockRate(c, identifierHash);
                boolean firstSlot = false;
                if (rate == null) {
''')
replace_once(p,
'''                        rate = new Rate(now, 1);
                    } catch (SQLException e) {
''',
'''                        rate = new Rate(now, 1);
                        firstSlot = true;
                    } catch (SQLException e) {
''')
replace_once(p,
'''                if (rate.windowStartedAt + rateWindowMillis <= now) {
                    try (PreparedStatement reset = c.prepareStatement(
                            "UPDATE clever_password_reset_rate SET window_started_at=?,request_count=1,updated_at=? WHERE identifier_hash=?")) {
                        reset.setLong(1, now); reset.setLong(2, now); reset.setString(3, identifierHash); reset.executeUpdate();
                    }
                    rate = new Rate(now, 1);
                } else if (rate.requestCount >= rateLimit) {
                    c.commit();
                    return new IssueResult(false, false, Math.max(1L, rate.windowStartedAt + rateWindowMillis - now));
                } else if (rate.requestCount > 0) {
                    try (PreparedStatement increment = c.prepareStatement(
                            "UPDATE clever_password_reset_rate SET request_count=request_count+1,updated_at=? WHERE identifier_hash=?")) {
                        increment.setLong(1, now); increment.setString(2, identifierHash); increment.executeUpdate();
                    }
                }
''',
'''                if (!firstSlot) {
                    if (rate.windowStartedAt + rateWindowMillis <= now) {
                        try (PreparedStatement reset = c.prepareStatement(
                                "UPDATE clever_password_reset_rate SET window_started_at=?,request_count=1,updated_at=? WHERE identifier_hash=?")) {
                            reset.setLong(1, now); reset.setLong(2, now); reset.setString(3, identifierHash); reset.executeUpdate();
                        }
                        rate = new Rate(now, 1);
                    } else if (rate.requestCount >= rateLimit) {
                        c.commit();
                        return new IssueResult(false, false, Math.max(1L, rate.windowStartedAt + rateWindowMillis - now));
                    } else {
                        try (PreparedStatement increment = c.prepareStatement(
                                "UPDATE clever_password_reset_rate SET request_count=request_count+1,updated_at=? WHERE identifier_hash=?")) {
                            increment.setLong(1, now); increment.setString(2, identifierHash); increment.executeUpdate();
                        }
                    }
                }
''')

# Every public recovery response, including success and token validation, must be uncacheable.
p = 'core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java'
replace_once(p,
'''            return GatewayResponse.json(200, JSON.createObjectNode().put("success", true)
                    .put("message", "If this email is registered, you will receive a reset link.").toString());
''',
'''            return new GatewayResponse(200, NO_STORE, JSON.createObjectNode().put("success", true)
                    .put("message", "If this email is registered, you will receive a reset link.")
                    .toString().getBytes(StandardCharsets.UTF_8));
''')
replace_once(p,
'''                case VALID -> GatewayResponse.json(200, JSON.createObjectNode().put("valid", true)
                        .put("message", "Reset token is valid")
                        .put("expires_at", Instant.ofEpochMilli(inspection.expiresAtEpochMillis()).toString()).toString());
''',
'''                case VALID -> new GatewayResponse(200, NO_STORE, JSON.createObjectNode().put("valid", true)
                        .put("message", "Reset token is valid")
                        .put("expires_at", Instant.ofEpochMilli(inspection.expiresAtEpochMillis()).toString())
                        .toString().getBytes(StandardCharsets.UTF_8));
''')
replace_once(p,
'''                        json(true, "Too many password reset requests; try again later"));
''',
'''                        json(false, "Too many password reset requests; try again later"));
''')
replace_once(p,
'''                case COMPLETED -> GatewayResponse.json(200, JSON.createObjectNode().put("success", true)
                        .put("message", "Password reset successfully").toString());
''',
'''                case COMPLETED -> new GatewayResponse(200, NO_STORE, JSON.createObjectNode().put("success", true)
                        .put("message", "Password reset successfully").toString().getBytes(StandardCharsets.UTF_8));
''')

# Fix test request construction to match the current GatewayRequest record shape exactly, and use the public
# ServiceLoader-backed migration constructor from the auth-package E2E fixture.
p = 'core/src/test/java/icu/funkye/clever/auth/PasswordResetApiE2ETest.java'
replace_once(p,
'''        return new GatewayRequest("POST", path, Map.of(), params, null,
                body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), null);
''',
'''        return new GatewayRequest("POST", path, "", Map.of(),
                body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), null, params);
''')
replace_once(p,
'''        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
''',
'''        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
''')

# Map.of is capped at ten entries; this fixture intentionally exercises more Context Forge-compatible aliases.
p = 'core/src/test/java/icu/funkye/clever/auth/PasswordResetSettingsTest.java'
replace_once(p,
'''        PasswordResetSettings settings = PasswordResetSettings.from(Map.of(
                "PASSWORD_RESET_RATE_LIMIT", "7", "PASSWORD_RESET_MIN_RESPONSE_MS", "10",
                "SMTP_ENABLED", "true", "SMTP_HOST", "mail.example.com", "SMTP_PORT", "465",
                "SMTP_FROM_EMAIL", "noreply@example.com", "SMTP_FROM_NAME", "Clever Ops",
                "SMTP_USE_TLS", "false", "SMTP_USE_SSL", "true", "SMTP_USER", "u", "SMTP_PASSWORD", "p",
                "UI_BASE_URL", "https://ui.example.com/base"));
''',
'''        PasswordResetSettings settings = PasswordResetSettings.from(Map.ofEntries(
                Map.entry("PASSWORD_RESET_RATE_LIMIT", "7"), Map.entry("PASSWORD_RESET_MIN_RESPONSE_MS", "10"),
                Map.entry("SMTP_ENABLED", "true"), Map.entry("SMTP_HOST", "mail.example.com"), Map.entry("SMTP_PORT", "465"),
                Map.entry("SMTP_FROM_EMAIL", "noreply@example.com"), Map.entry("SMTP_FROM_NAME", "Clever Ops"),
                Map.entry("SMTP_USE_TLS", "false"), Map.entry("SMTP_USE_SSL", "true"), Map.entry("SMTP_USER", "u"),
                Map.entry("SMTP_PASSWORD", "p"), Map.entry("UI_BASE_URL", "https://ui.example.com/base")));
''')

print('hardened password reset materialization')
