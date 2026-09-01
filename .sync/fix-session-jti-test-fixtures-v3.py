from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:120]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


# Match the current authoritative ApiTokenRecord shape in the negative logout test.
TEST = "core/src/test/java/icu/funkye/clever/auth/AuthApiSessionLogoutTest.java"
replace_once(
    TEST,
    '''        ApiTokenRecord apiRecord = new ApiTokenRecord("api-jti", "user-1", java.util.Set.of("tools.read"),
                null, false, now, now + 3600, 0);
''',
    '''        ApiTokenRecord apiRecord = new ApiTokenRecord("api-jti", "user-1", "logout-negative",
                java.util.Set.of("tools.read"), null, false, now, now + 3600, null);
'''
)

# Do not add a compatibility AuthService constructor: production must never be able to omit the
# authoritative session catalog. Existing test fixtures instead receive an explicit fail-closed store.
FACTORY = "core/src/test/java/icu/funkye/clever/mcpapps/TestAuthFactory.java"
replace_once(
    FACTORY,
    '''        return new AuthService(CleverConfig.fromSystem(), new LocalJwtService(Optional.empty()),
                new EmptyApiTokenStore(), new EmptyIdentityStore());
''',
    '''        return new AuthService(CleverConfig.fromSystem(), new LocalJwtService(Optional.empty()),
                new EmptyApiTokenStore(), new EmptyIdentityStore(),
                new SessionTokenService(new EmptySessionTokenStore()));
'''
)
replace_once(
    FACTORY,
    '''    private static final class EmptyApiTokenStore implements ApiTokenStore {
''',
    '''    private static final class EmptySessionTokenStore implements SessionTokenStore {
        @Override public void create(SessionTokenRecord record) { throw new UnsupportedOperationException(); }
        @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
        @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
        @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
    }

    private static final class EmptyApiTokenStore implements ApiTokenStore {
'''
)

print("fixed session JTI test fixture wiring without adding a production bypass constructor")
