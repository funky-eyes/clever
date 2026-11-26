package icu.funkye.clever.persistence;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Extensible registry of durable domain-store implementations exposed by a storage backend.
 *
 * <p>Store capabilities are keyed by their domain interface rather than by fields on a central record. Adding a new
 * durable domain therefore does not require expanding a global storage constructor or modifying unrelated backends.
 * The application uses {@link #require(Class)} for mandatory capabilities and can use {@link #find(Class)} for
 * optional/extension capabilities.</p>
 */
public final class StoreRegistry {
    private final Map<Class<?>, Object> stores;

    private StoreRegistry(Map<Class<?>, Object> stores) {
        this.stores = Map.copyOf(stores);
    }

    public static Builder builder() {
        return new Builder();
    }

    public <T> T require(Class<T> type) {
        return find(type)
                .orElseThrow(() -> new IllegalStateException(
                        "Storage backend does not provide required store capability: " + type.getName()));
    }

    public <T> Optional<T> find(Class<T> type) {
        Object value = stores.get(type);
        return value == null ? Optional.empty() : Optional.of(type.cast(value));
    }

    public boolean supports(Class<?> type) {
        return stores.containsKey(type);
    }

    public Map<Class<?>, Object> capabilities() {
        return stores;
    }

    public static final class Builder {
        private final LinkedHashMap<Class<?>, Object> stores = new LinkedHashMap<>();

        public <T> Builder add(Class<T> type, T implementation) {
            if (type == null || implementation == null)
                throw new IllegalArgumentException("store type/implementation required");
            if (!type.isInterface())
                throw new IllegalArgumentException(
                        "store capability key must be a domain interface: " + type.getName());
            if (!type.isInstance(implementation)) {
                throw new IllegalArgumentException(
                        implementation.getClass().getName() + " does not implement " + type.getName());
            }
            Object previous = stores.putIfAbsent(type, implementation);
            if (previous != null && previous != implementation) {
                throw new IllegalStateException("Duplicate store capability: " + type.getName());
            }
            return this;
        }

        public StoreRegistry build() {
            return new StoreRegistry(stores);
        }
    }
}
