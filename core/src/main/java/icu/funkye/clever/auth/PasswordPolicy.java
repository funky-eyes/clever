package icu.funkye.clever.auth;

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
            throw new IllegalArgumentException(
                    "Password must contain at least " + settings.minLength() + " characters");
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
