package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StorageBackendFactoryNativeRuntimeTest {
    private static final String IMAGE_CODE = "org.graalvm.nativeimage.imagecode";
    private static final String MYSQL_CLEANUP = "com.mysql.cj.disableAbandonedConnectionCleanup";

    private String originalImageCode;
    private String originalMysqlCleanup;

    @BeforeEach
    void captureSystemProperties() {
        originalImageCode = System.getProperty(IMAGE_CODE);
        originalMysqlCleanup = System.getProperty(MYSQL_CLEANUP);
    }

    @AfterEach
    void restoreSystemProperties() {
        restore(IMAGE_CODE, originalImageCode);
        restore(MYSQL_CLEANUP, originalMysqlCleanup);
    }

    @Test
    void leavesJvmCleanupSettingUntouched() {
        System.clearProperty(IMAGE_CODE);
        System.setProperty(MYSQL_CLEANUP, "false");

        StorageBackendFactory.configureNativeMysqlRuntime();

        assertThat(System.getProperty(MYSQL_CLEANUP)).isEqualTo("false");
    }

    @Test
    void disablesConnectorCleanupThreadByDefaultInNativeRuntime() {
        System.setProperty(IMAGE_CODE, "runtime");
        System.clearProperty(MYSQL_CLEANUP);

        StorageBackendFactory.configureNativeMysqlRuntime();

        assertThat(System.getProperty(MYSQL_CLEANUP)).isEqualTo("true");
    }

    @Test
    void acceptsExplicitNativeCleanupDisablement() {
        System.setProperty(IMAGE_CODE, "runtime");
        System.setProperty(MYSQL_CLEANUP, "true");

        assertThatCode(StorageBackendFactory::configureNativeMysqlRuntime)
                .doesNotThrowAnyException();
        assertThat(System.getProperty(MYSQL_CLEANUP)).isEqualTo("true");
    }

    @Test
    void rejectsNativeCleanupThreadEnablement() {
        System.setProperty(IMAGE_CODE, "runtime");
        System.setProperty(MYSQL_CLEANUP, "false");

        assertThatThrownBy(StorageBackendFactory::configureNativeMysqlRuntime)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(MYSQL_CLEANUP)
                .hasMessageContaining("classpath-root");
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
