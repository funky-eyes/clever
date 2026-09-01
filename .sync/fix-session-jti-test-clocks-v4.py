from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:120]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


SERVICE_TEST = "core/src/test/java/icu/funkye/clever/auth/SessionTokenServiceTest.java"
replace_once(
    SERVICE_TEST,
    '''        AtomicLong now = new AtomicLong(1_800_000_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = service.issue(jwt, "user-1", Set.of("team-a"),
                now.get(), now.get() + 3600);
''',
    '''        long base = java.time.Instant.now().getEpochSecond();
        AtomicLong now = new AtomicLong(base);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = service.issue(jwt, "user-1", Set.of("team-a"),
                base, base + 3600);
'''
)
replace_once(
    SERVICE_TEST,
    '''        AtomicLong now = new AtomicLong(30_000L);
        SessionTokenService replicaA = new SessionTokenService(store, now::get);
        SessionTokenService replicaB = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = replicaA.issue(jwt, "user-1", Set.of(), 30_000, 31_000);
''',
    '''        long base = java.time.Instant.now().getEpochSecond();
        AtomicLong now = new AtomicLong(base);
        SessionTokenService replicaA = new SessionTokenService(store, now::get);
        SessionTokenService replicaB = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = replicaA.issue(jwt, "user-1", Set.of(), base, base + 1_000);
'''
)
replace_once(
    SERVICE_TEST,
    '''        SessionTokenService service = new SessionTokenService(failing, () -> 40_000L);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), 40_000, 41_000))
''',
    '''        long base = java.time.Instant.now().getEpochSecond();
        SessionTokenService service = new SessionTokenService(failing, () -> base);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), base, base + 1_000))
'''
)

LOGIN_TEST = "core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java"
replace_once(
    LOGIN_TEST,
    '''        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AuthApi api = api(identity(user), protection, now, new LoginProtectionSettings(
                1, Duration.ofSeconds(60), Duration.ZERO), new AtomicLong(), ignored -> { });

        GatewayResponse bad = api.login(request("alice", "wrong-password-123"));
        assertThat(bad.status()).isEqualTo(401);
        assertSensitiveNoStore(bad);
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 60_000L);

        GatewayResponse lockedCorrect = api.login(request("alice", PASSWORD));
        assertThat(lockedCorrect.status()).isEqualTo(401);
        assertThat(lockedCorrect.body()).isEqualTo(bad.body());
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 60_000L);

        now.addAndGet(60_001L);
''',
    '''        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        AuthApi api = api(identity(user), protection, now, new LoginProtectionSettings(
                1, Duration.ofSeconds(1), Duration.ZERO), new AtomicLong(), ignored -> { });

        GatewayResponse bad = api.login(request("alice", "wrong-password-123"));
        assertThat(bad.status()).isEqualTo(401);
        assertSensitiveNoStore(bad);
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 1_000L);

        GatewayResponse lockedCorrect = api.login(request("alice", PASSWORD));
        assertThat(lockedCorrect.status()).isEqualTo(401);
        assertThat(lockedCorrect.body()).isEqualTo(bad.body());
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 1_000L);

        now.addAndGet(1_001L);
'''
)
replace_once(
    LOGIN_TEST,
    '''    private static SessionTokenService sessionService() {
        return new SessionTokenService(new InMemorySessionTokenStore(), () -> 1_800_000_000L);
    }
''',
    '''    private static SessionTokenService sessionService() {
        return new SessionTokenService(new InMemorySessionTokenStore(),
                () -> java.time.Instant.now().getEpochSecond());
    }
'''
)

print("aligned session JTI test clocks with strict JWT iat/exp validation")
