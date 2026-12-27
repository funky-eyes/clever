package icu.funkye.clever.routing;

import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * A non-inheritable binding for synchronous dispatch on a platform or virtual thread.
 * Restore the previous value explicitly, including when a nested call suspends or fails.
 * Asynchronous continuations must still capture their own snapshot.
 */
public final class RequestBinding<T> {
    private final ThreadLocal<T> binding = new ThreadLocal<>();

    public T current() {
        return binding.get();
    }

    public <R> R call(T value, Callable<R> action) throws Exception {
        T previous = binding.get();
        binding.set(Objects.requireNonNull(value));
        try {
            return action.call();
        } finally {
            if (previous == null) binding.remove();
            else binding.set(previous);
        }
    }
}
