package icu.funkye.clever.registry;

public final class OptimisticLockException extends Exception {
    public OptimisticLockException(String message) {
        super(message);
    }
}
