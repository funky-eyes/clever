from pathlib import Path

BASE = Path('.')


def write(path, content):
    p = BASE / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')


def replace_once(path, old, new):
    p = BASE / path
    text = p.read_text(encoding='utf-8')
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'expected exactly one anchor in {path}, got {count}: {old[:100]!r}')
    p.write_text(text.replace(old, new, 1), encoding='utf-8')

write('core/src/main/java/icu/funkye/clever/auth/PasswordPolicySettings.java', '''package icu.funkye.clever.auth;

import java.util.Map;
import java.util.Objects;

/** Configurable local-password strength policy. Defaults preserve Clever's existing 12-character contract. */
public record PasswordPolicySettings(
        int minLength,
        int maxLength,
        boolean requireUppercase,
        boolean requireLowercase,
        boolean requireNumbers,
        boolean requireSpecial) {
    private static final int MIN_ALLOWED = 8;
    private static final int MAX_ALLOWED = 4096;

    public PasswordPolicySettings {
        if (minLength < MIN_ALLOWED || minLength > 256) {
            throw new IllegalArgumentException("Password minimum length must be between 8 and 256");
        }
        if (maxLength < minLength || maxLength > MAX_ALLOWED) {
            throw new IllegalArgumentException("Password maximum length must be between minimum length and 4096");
        }
    }

    public static PasswordPolicySettings defaults() {
        return new PasswordPolicySettings(12, 1024, false, false, false, false);
    }

    public static PasswordPolicySettings fromSystem() {
        return from(System.getenv());
    }

    static PasswordPolicySettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        PasswordPolicySettings defaults = defaults();
        return new PasswordPolicySettings(
                integer(env, "CLEVER_PASSWORD_MIN_LENGTH", defaults.minLength()),
                integer(env, "CLEVER_PASSWORD_MAX_LENGTH", defaults.maxLength()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_UPPERCASE", defaults.requireUppercase()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_LOWERCASE", defaults.requireLowercase()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_NUMBERS", defaults.requireNumbers()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_SPECIAL", defaults.requireSpecial()));
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        try { return Integer.parseInt(value); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(name + " must be an integer", e); }
    }

    private static boolean bool(Map<String, String> env, String name, boolean fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordPolicy.java', '''package icu.funkye.clever.auth;

import java.util.Objects;

/** Stateless validator for local passwords. It never copies the secret into a String. */
public final class PasswordPolicy {
    private final PasswordPolicySettings settings;

    public PasswordPolicy(PasswordPolicySettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public static PasswordPolicy defaults() {
        return new PasswordPolicy(PasswordPolicySettings.defaults());
    }

    public PasswordPolicySettings settings() {
        return settings;
    }

    public void validate(char[] password) {
        if (password == null) throw new IllegalArgumentException("Password is required");
        int codePoints = Character.codePointCount(password, 0, password.length);
        if (codePoints < settings.minLength()) {
            throw new IllegalArgumentException("Password must contain at least " + settings.minLength() + " characters");
        }
        if (codePoints > settings.maxLength()) {
            throw new IllegalArgumentException("Password must contain at most " + settings.maxLength() + " characters");
        }
        boolean upper = false;
        boolean lower = false;
        boolean number = false;
        boolean special = false;
        for (int offset = 0; offset < password.length; ) {
            int cp = Character.codePointAt(password, offset, password.length);
            upper |= Character.isUpperCase(cp);
            lower |= Character.isLowerCase(cp);
            number |= Character.isDigit(cp);
            special |= !Character.isLetterOrDigit(cp);
            offset += Character.charCount(cp);
        }
        if (settings.requireUppercase() && !upper) {
            throw new IllegalArgumentException("Password must contain at least one uppercase letter");
        }
        if (settings.requireLowercase() && !lower) {
            throw new IllegalArgumentException("Password must contain at least one lowercase letter");
        }
        if (settings.requireNumbers() && !number) {
            throw new IllegalArgumentException("Password must contain at least one number");
        }
        if (settings.requireSpecial() && !special) {
            throw new IllegalArgumentException("Password must contain at least one special character");
        }
    }
}
''')

# PasswordHasher is a KDF primitive, not the business-policy authority.
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordHasher.java',
'''    public static String hash(char[] password) {
        if (password == null || password.length < 12) {
            throw new IllegalArgumentException("bootstrap password must contain at least 12 characters");
        }
''',
'''    public static String hash(char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("password must not be empty");
        }
''')

# Identity management: keep compatibility constructors for tests/extensions but production passes one shared policy.
replace_once('core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java',
'''    private final IdentityStore identities;
    private final AuditTrailService audit;

    public IdentityAdminApi(AuthService auth, IdentityStore identities) {
        this(auth, identities, null);
    }

    public IdentityAdminApi(AuthService auth, IdentityStore identities, AuditTrailService audit) {
        this.auth = auth;
        this.identities = identities;
        this.audit = audit;
    }
''',
'''    private final IdentityStore identities;
    private final AuditTrailService audit;
    private final PasswordPolicy passwordPolicy;

    public IdentityAdminApi(AuthService auth, IdentityStore identities) {
        this(auth, identities, null, PasswordPolicy.defaults());
    }

    public IdentityAdminApi(AuthService auth, IdentityStore identities, AuditTrailService audit) {
        this(auth, identities, audit, PasswordPolicy.defaults());
    }

    public IdentityAdminApi(AuthService auth, IdentityStore identities, AuditTrailService audit,
                            PasswordPolicy passwordPolicy) {
        this.auth = auth;
        this.identities = identities;
        this.audit = audit;
        this.passwordPolicy = java.util.Objects.requireNonNull(passwordPolicy, "passwordPolicy");
    }
''')
replace_once('core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java',
'''        try {
            user = identities.createUser(username, email, displayName, PasswordHasher.hash(password),
''',
'''        try {
            passwordPolicy.validate(password);
            user = identities.createUser(username, email, displayName, PasswordHasher.hash(password),
''')

# Self-service password change uses the same policy after current-password verification and before hashing.
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordApi.java',
'''    private final LoginProtectionSettings loginSettings;
    private final LongSupplier epochMillis;
''',
'''    private final LoginProtectionSettings loginSettings;
    private final PasswordPolicy passwordPolicy;
    private final LongSupplier epochMillis;
''')
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordApi.java',
'''    public PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                       LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {
        this(auth, identities, credentials, loginProtection, loginSettings,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
''',
'''    public PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                       LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {
        this(auth, identities, credentials, loginProtection, loginSettings, PasswordPolicy.defaults());
    }

    public PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                       LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                       PasswordPolicy passwordPolicy) {
        this(auth, identities, credentials, loginProtection, loginSettings, passwordPolicy,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
        this(auth, identities, credentials, loginProtection, loginSettings, PasswordPolicy.defaults(),
                epochMillis, nanoTime, parkNanos);
    }

    PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                PasswordPolicy passwordPolicy, LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
''')
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordApi.java',
'''        this.loginProtection = Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = Objects.requireNonNull(loginSettings, "loginSettings");
        this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis");
''',
'''        this.loginProtection = Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = Objects.requireNonNull(loginSettings, "loginSettings");
        this.passwordPolicy = Objects.requireNonNull(passwordPolicy, "passwordPolicy");
        this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis");
''')
replace_once('core/src/main/java/icu/funkye/clever/auth/PasswordApi.java',
'''            String newHash = PasswordHasher.hash(replacement);
''',
'''            passwordPolicy.validate(replacement);
            String newHash = PasswordHasher.hash(replacement);
''')

# One process-wide policy instance feeds bootstrap, admin user creation and self-service change.
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''import icu.funkye.clever.auth.PasswordApi;
import icu.funkye.clever.auth.PasswordHasher;
''',
'''import icu.funkye.clever.auth.PasswordApi;
import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.PasswordPolicy;
import icu.funkye.clever.auth.PasswordPolicySettings;
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();
        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
''',
'''        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();
        PasswordPolicy passwordPolicy = new PasswordPolicy(PasswordPolicySettings.fromSystem());
        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        seedBootstrapAdmin(config, identities);
''',
'''        seedBootstrapAdmin(config, identities, passwordPolicy);
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings).register(router);
''',
'''        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings, passwordPolicy).register(router);
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        new IdentityAdminApi(auth, identities, audit).register(router);
''',
'''        new IdentityAdminApi(auth, identities, audit, passwordPolicy).register(router);
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''    private static void seedBootstrapAdmin(CleverConfig config, IdentityStore identities) throws Exception {
''',
'''    private static void seedBootstrapAdmin(CleverConfig config, IdentityStore identities,
                                           PasswordPolicy passwordPolicy) throws Exception {
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        try {
            identities.ensureBootstrapAdmin(config.bootstrapAdminUsername().orElseThrow(),
                    config.bootstrapAdminEmail().orElse(null), PasswordHasher.hash(password));
''',
'''        try {
            passwordPolicy.validate(password);
            identities.ensureBootstrapAdmin(config.bootstrapAdminUsername().orElseThrow(),
                    config.bootstrapAdminEmail().orElse(null), PasswordHasher.hash(password));
''')

write('core/src/test/java/icu/funkye/clever/auth/PasswordPolicySettingsTest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class PasswordPolicySettingsTest {
    @Test
    void defaultsPreserveExistingCleverMinimumWithoutNewComplexityRequirements() {
        assertThat(PasswordPolicySettings.from(Map.of())).isEqualTo(
                new PasswordPolicySettings(12, 1024, false, false, false, false));
    }

    @Test
    void parsesAllSupportedPolicySettingsStrictly() {
        PasswordPolicySettings settings = PasswordPolicySettings.from(Map.of(
                "CLEVER_PASSWORD_MIN_LENGTH", "14",
                "CLEVER_PASSWORD_MAX_LENGTH", "128",
                "CLEVER_PASSWORD_REQUIRE_UPPERCASE", "true",
                "CLEVER_PASSWORD_REQUIRE_LOWERCASE", "true",
                "CLEVER_PASSWORD_REQUIRE_NUMBERS", "true",
                "CLEVER_PASSWORD_REQUIRE_SPECIAL", "true"));
        assertThat(settings).isEqualTo(new PasswordPolicySettings(14, 128, true, true, true, true));
    }

    @Test
    void rejectsInvalidBooleanAndLengthRanges() {
        assertThatThrownBy(() -> PasswordPolicySettings.from(Map.of(
                "CLEVER_PASSWORD_REQUIRE_UPPERCASE", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PasswordPolicySettings(7, 128, false, false, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PasswordPolicySettings(64, 32, false, false, false, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')

write('core/src/test/java/icu/funkye/clever/auth/PasswordPolicyTest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {
    @Test
    void defaultPolicyKeepsTheExistingTwelveCharacterCompatibilityContract() {
        PasswordPolicy policy = PasswordPolicy.defaults();
        assertThatCode(() -> policy.validate("lowercase-12".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy.validate("short-11abc".toCharArray()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 12");
    }

    @Test
    void configuredComplexityRequiresEveryEnabledCategory() {
        PasswordPolicy policy = new PasswordPolicy(new PasswordPolicySettings(12, 128, true, true, true, true));
        assertThatCode(() -> policy.validate("Strong-Password9".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy.validate("lower-password9".toCharArray())).hasMessageContaining("uppercase");
        assertThatThrownBy(() -> policy.validate("UPPER-PASSWORD9".toCharArray())).hasMessageContaining("lowercase");
        assertThatThrownBy(() -> policy.validate("Strong-Password".toCharArray())).hasMessageContaining("number");
        assertThatThrownBy(() -> policy.validate("StrongPassword9".toCharArray())).hasMessageContaining("special");
    }

    @Test
    void countsUnicodeCodePointsAndEnforcesMaximumLength() {
        PasswordPolicy exact = new PasswordPolicy(new PasswordPolicySettings(8, 8, false, false, false, false));
        assertThatCode(() -> exact.validate("abcdefg😀".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> exact.validate("abcdefgh😀".toCharArray())).hasMessageContaining("at most 8");
    }
}
''')

# Prove the KDF primitive no longer embeds policy; all production callers are guarded separately.
replace_once('core/src/test/java/icu/funkye/clever/auth/PasswordHasherTest.java',
'''class PasswordHasherTest {
    @Test
    void verifiesOnlyTheOriginalPassword() {
''',
'''class PasswordHasherTest {
    @Test
    void hashingPrimitiveDoesNotOwnPasswordStrengthPolicy() {
        char[] shortInternalSecret = "x".toCharArray();
        String encoded = PasswordHasher.hash(shortInternalSecret);
        assertThat(PasswordHasher.verify(shortInternalSecret, encoded)).isTrue();
    }

    @Test
    void verifiesOnlyTheOriginalPassword() {
''')

# E2E: strict policy must reject weak replacement without mutating the old credential/session state.
p = BASE / 'core/src/test/java/icu/funkye/clever/auth/PasswordApiE2ETest.java'
text = p.read_text(encoding='utf-8')
anchor = '''    @Test
    void wrongCurrentPasswordUsesLoginFailureThrottleAndDoesNotChangeCredential() throws Exception {
'''
insert = '''    @Test
    void configuredPasswordPolicyRejectsWeakReplacementWithoutMutatingCredential() throws Exception {
        PasswordPolicy strict = new PasswordPolicy(new PasswordPolicySettings(12, 128, true, true, true, true));
        Fixture f = fixture(strict);
        String token = JSON.readTree(f.login.login(f.loginRequest(OLD)).body()).path("access_token").asText();
        GatewayResponse weak = f.passwords.changePassword(changeRequest(
                token, OLD, "lowercase-only-123", "lowercase-only-123"));
        assertThat(weak.status()).isEqualTo(400);
        assertThat(new String(weak.body(), StandardCharsets.UTF_8)).contains("uppercase");
        assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(200);
        assertThat(f.identities.findUserById(f.user.id())).get().extracting(UserRecord::version).isEqualTo(0L);
    }

    @Test
    void wrongCurrentPasswordUsesLoginFailureThrottleAndDoesNotChangeCredential() throws Exception {
'''
if text.count(anchor) != 1:
    raise SystemExit('PasswordApiE2ETest test anchor missing')
text = text.replace(anchor, insert, 1)
text = text.replace('''    private static Fixture fixture() throws Exception {
''', '''    private static Fixture fixture() throws Exception {
        return fixture(PasswordPolicy.defaults());
    }

    private static Fixture fixture(PasswordPolicy policy) throws Exception {
''', 1)
text = text.replace('''        PasswordApi passwords = new PasswordApi(auth, identities, new JdbcLocalCredentialStore(ds), protection, settings,
                System::currentTimeMillis, System::nanoTime, ignored -> { });
''', '''        PasswordApi passwords = new PasswordApi(auth, identities, new JdbcLocalCredentialStore(ds), protection, settings,
                policy, System::currentTimeMillis, System::nanoTime, ignored -> { });
''', 1)
p.write_text(text, encoding='utf-8')

print('materialized unified configurable password policy')
