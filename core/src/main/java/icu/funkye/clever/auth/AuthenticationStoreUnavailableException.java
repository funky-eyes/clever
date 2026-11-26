package icu.funkye.clever.auth;

/** An authoritative authentication store could not be consulted; this is not an invalid credential. */
public final class AuthenticationStoreUnavailableException extends RuntimeException {
    AuthenticationStoreUnavailableException(String message) {
        super(message);
    }
}
