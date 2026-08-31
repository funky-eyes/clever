from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    if text.count(old) != 1:
        raise SystemExit(f"expected exactly one anchor in {path}: {old[:100]!r}, found {text.count(old)}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


AUTH = "core/src/main/java/icu/funkye/clever/auth/AuthApi.java"
replace_once(
    AUTH,
    '''            UserRecord user = identities.findUserByLogin(credentials.login()).orElse(null);
            long nowMillis = epochMillis.getAsLong();
            if (user == null || !user.enabled() || user.passwordHash() == null) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            if (loginProtection.isLocked(user.id(), nowMillis)) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            if (!PasswordHasher.verify(password, user.passwordHash())) {
                loginProtection.recordFailure(user.id(), nowMillis, loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCredentials(startedNanos);
            }
            // Password verification is intentionally outside the DB critical section. The success publication then
            // locks the user row and fails closed if another replica crossed the lockout threshold in the meantime.
            if (!loginProtection.acceptSuccess(user.id(), nowMillis)) {
                return invalidCredentials(startedNanos);
            }
            long nowSeconds = Math.floorDiv(nowMillis, 1_000L);
''',
    '''            UserRecord user = identities.findUserByLogin(credentials.login()).orElse(null);
            if (user == null || !user.enabled() || user.passwordHash() == null) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            long lockCheckNow = epochMillis.getAsLong();
            if (loginProtection.isLocked(user.id(), lockCheckNow)) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            if (!PasswordHasher.verify(password, user.passwordHash())) {
                // Publish the failure using time observed after PBKDF2. A slow password verification must not shorten
                // the durable lockout window by backdating the threshold crossing to request start.
                long failureNow = epochMillis.getAsLong();
                loginProtection.recordFailure(user.id(), failureNow, loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCredentials(startedNanos);
            }
            // Password verification is intentionally outside the DB critical section. The success publication then
            // re-observes time, locks the user row and fails closed if another replica crossed the threshold meanwhile.
            long successNow = epochMillis.getAsLong();
            if (!loginProtection.acceptSuccess(user.id(), successNow)) {
                return invalidCredentials(startedNanos);
            }
            long nowSeconds = Math.floorDiv(successNow, 1_000L);
'''
)

TEST = "core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java"
replace_once(
    TEST,
    '''    @Test
    void enforcesConfiguredFailureFloorWithoutSleepingTheNettyEventLoop() {
''',
    '''    @Test
    void recordsFailureWithTimeObservedAfterPasswordVerification() {
        UserRecord user = user("alice", PASSWORD);
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong clockReads = new AtomicLong();
        java.util.function.LongSupplier epoch = () -> clockReads.getAndIncrement() == 0 ? 1_000L : 2_000L;
        AtomicLong nanos = new AtomicLong();
        AuthApi api = new AuthApi(identity(user), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                epoch, nanos::get, ignored -> { });

        GatewayResponse response = api.login(request("alice", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertThat(protection.lastRecordFailureNow).isEqualTo(2_000L);
        assertThat(clockReads.get()).isEqualTo(2L);
    }

    @Test
    void enforcesConfiguredFailureFloorWithoutSleepingTheNettyEventLoop() {
'''
)
replace_once(
    TEST,
    '''        private int recordFailureCalls;

        @Override public synchronized boolean isLocked(String userId, long nowEpochMillis) {
''',
    '''        private int recordFailureCalls;
        private long lastRecordFailureNow = -1L;

        @Override public synchronized boolean isLocked(String userId, long nowEpochMillis) {
'''
)
replace_once(
    TEST,
    '''            recordFailureCalls++;
            if (lockedUntil > nowEpochMillis) return new LoginFailure(failures, lockedUntil);
''',
    '''            recordFailureCalls++;
            lastRecordFailureNow = nowEpochMillis;
            if (lockedUntil > nowEpochMillis) return new LoginFailure(failures, lockedUntil);
'''
)

print("hardened login lockout/session timestamps after password verification")
