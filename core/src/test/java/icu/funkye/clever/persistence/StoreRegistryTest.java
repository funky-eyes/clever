package icu.funkye.clever.persistence;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoreRegistryTest {
    @Test
    void resolvesCapabilitiesByDomainInterface() {
        SampleStore implementation = () -> "ok";
        StoreRegistry stores =
                StoreRegistry.builder().add(SampleStore.class, implementation).build();

        assertThat(stores.require(SampleStore.class)).isSameAs(implementation);
        assertThat(stores.find(SampleStore.class)).contains(implementation);
        assertThat(stores.supports(SampleStore.class)).isTrue();
        assertThat(stores.find(OtherStore.class)).isEmpty();
    }

    @Test
    void failsClosedForMissingMandatoryCapability() {
        StoreRegistry stores = StoreRegistry.builder().build();
        assertThatThrownBy(() -> stores.require(SampleStore.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SampleStore.class.getName());
    }

    @Test
    void rejectsConcreteCapabilityKeysAndDuplicateRegistrations() {
        SampleStore first = () -> "one";
        SampleStore second = () -> "two";
        StoreRegistry.Builder builder = StoreRegistry.builder().add(SampleStore.class, first);

        assertThatThrownBy(() -> builder.add(SampleStore.class, second))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate store capability");
        assertThatThrownBy(() -> StoreRegistry.builder().add(ConcreteStore.class, new ConcreteStore()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain interface");
    }

    private interface SampleStore {
        String value();
    }

    private interface OtherStore {}

    private static final class ConcreteStore {}
}
