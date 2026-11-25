package icu.funkye.clever.server;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncLoggingConfigurationTest {
    @Test
    void productionRootUsesBoundedNonblockingAsyncAppender() {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var root = context.getLogger(Logger.ROOT_LOGGER_NAME);
        var async = (AsyncAppender) root.getAppender("ASYNC");
        assertThat(async).isNotNull();
        assertThat(async.isStarted()).isTrue();
        assertThat(async.getQueueSize()).isEqualTo(8192);
        assertThat(async.getDiscardingThreshold()).isZero();
        assertThat(async.isNeverBlock()).isTrue();
        assertThat(async.getMaxFlushTime()).isEqualTo(5000);
        assertThat(async.getAppender("STDOUT")).isNotNull();
        assertThat(root.getAppender("BUSINESS_ASYNC")).isNull();
    }

    @Test
    void fileConfigurationUsesSeparateBoundedRollingFiles(@TempDir Path dir) throws Exception {
        var context = new LoggerContext();
        context.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        context.putProperty("CLEVER_LOG_HOME", dir.toString());
        context.putProperty("CLEVER_LOG_CONFIGURATION", "logback-file.xml");
        var configurator = new JoranConfigurator();
        configurator.setContext(context);
        context.start();
        try {
            configurator.doConfigure(getClass().getClassLoader().getResource("logback.xml"));
            var root = context.getLogger(Logger.ROOT_LOGGER_NAME);
            assertThat(root.getAppender("ASYNC")).isNull();
            var business = (AsyncAppender) root.getAppender("BUSINESS_ASYNC");
            var access = (AsyncAppender)
                    context.getLogger("icu.funkye.clever.access").getAppender("ACCESS_ASYNC");
            for (var async : new AsyncAppender[] {business, access}) {
                assertThat(async.isStarted()).isTrue();
                assertThat(async.getQueueSize()).isEqualTo(8192);
                assertThat(async.isNeverBlock()).isTrue();
                var file = (RollingFileAppender<?>) async.iteratorForAppenders().next();
                assertThat(file.isStarted()).isTrue();
                var rolling = (FixedWindowRollingPolicy) file.getRollingPolicy();
                assertThat(rolling.getMinIndex()).isEqualTo(1);
                assertThat(rolling.getMaxIndex()).isEqualTo(9);
                var triggering = (SizeBasedTriggeringPolicy<?>) file.getTriggeringPolicy();
                assertThat(triggering.getMaxFileSize().getSize()).isEqualTo(100L * 1024 * 1024);
            }
        } finally {
            context.stop();
        }
    }

    @Test
    void directLaunchUsesConsoleWithoutFiles(@TempDir Path dir) throws Exception {
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + dir,
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                LoggingProbe.class.getName());
        builder.environment().remove("CLEVER_LOG_CONFIGURATION");
        builder.environment().put("CLEVER_LOG_HOME", dir.resolve("unused").toString());
        var process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .contains("access directory test", "business directory test");
        try (var files = Files.list(dir)) {
            assertThat(files.findAny()).isEmpty();
        }
    }

    @Test
    void distributionLauncherSelectsRealFileLogging(@TempDir Path dir) throws Exception {
        var source = Path.of("distribution/bin/clever");
        if (!Files.exists(source)) source = Path.of("../distribution/bin/clever");
        for (var name : new String[] {"bin", "conf", "meta"}) Files.createDirectories(dir.resolve(name));
        var launcher = Files.copy(source, dir.resolve("bin/clever"));
        assertThat(launcher.toFile().setExecutable(true)).isTrue();
        Files.writeString(dir.resolve("meta/runtime"), "aot\n");
        var binary = dir.resolve("bin/clever-server");
        Files.writeString(binary, "#!/bin/sh\nexec \"$PROBE_JAVA\" -cp \"$PROBE_CLASSPATH\" \"$PROBE_CLASS\"\n");
        assertThat(binary.toFile().setExecutable(true)).isTrue();
        var builder = new ProcessBuilder(launcher.toString(), "run");
        builder.environment()
                .put(
                        "PROBE_JAVA",
                        Path.of(System.getProperty("java.home"), "bin", "java").toString());
        builder.environment()
                .put(
                        "PROBE_CLASSPATH",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        builder.environment().put("PROBE_CLASS", LoggingProbe.class.getName());
        builder.environment()
                .put("CLEVER_LOG_HOME", dir.resolve("application logs").toString());
        var process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue())
                .as(new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8))
                .isZero();
        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .doesNotContain("access directory test", "business directory test");
        assertThat(Files.readString(dir.resolve("application logs/clever.log"))).contains("business directory test");
        assertThat(Files.readString(dir.resolve("application logs/access.log"))).contains("access directory test");
    }

    @Test
    void accessDirectoryDefaultsToUserHomeAndSupportsOverrides(@TempDir Path dir) throws Exception {
        Path userHome = dir.resolve("home");
        Path propertyHome = dir.resolve("property");
        Path environmentHome = dir.resolve("environment");
        assertAccessDirectory(userHome.resolve("logs/clever"), userHome, null, null);
        assertAccessDirectory(propertyHome, userHome, propertyHome, null);
        assertAccessDirectory(environmentHome, userHome, propertyHome, environmentHome);
    }

    private void assertAccessDirectory(Path expected, Path userHome, Path propertyHome, Path environmentHome)
            throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Duser.home=" + userHome);
        if (propertyHome != null) command.add("-Dlog.home=" + propertyHome);
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(LoggingProbe.class.getName());
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("CLEVER_LOG_CONFIGURATION", "logback-file.xml");
        builder.environment().remove("CLEVER_LOG_HOME");
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        if (environmentHome != null) builder.environment().put("CLEVER_LOG_HOME", environmentHome.toString());
        var process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .doesNotContain("business directory test", "access directory test");
        assertThat(Files.readString(expected.resolve("access.log"))).contains("access directory test");
        assertThat(Files.readString(expected.resolve("clever.log")))
                .contains("business directory test")
                .doesNotContain("access directory test");
    }

    public static class LoggingProbe {
        public static void main(String[] args) {
            LoggerFactory.getLogger("icu.funkye.clever.access").info("access directory test");
            LoggerFactory.getLogger("icu.funkye.clever.test").info("business directory test");
            ((LoggerContext) LoggerFactory.getILoggerFactory()).stop();
        }
    }

    @Test
    void unwritableLogDirectoryReportsConfigurationErrorToStandardError(@TempDir Path dir) throws Exception {
        Path invalid = Files.writeString(dir.resolve("not-a-directory"), "file");
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                LoggingProbe.class.getName());
        builder.environment().put("CLEVER_LOG_CONFIGURATION", "logback-file.xml");
        builder.environment().put("CLEVER_LOG_HOME", invalid.toString());
        var process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8))
                .contains("ERROR", "BUSINESS_FILE", "ACCESS_FILE");
    }

    @Test
    void configuredAppenderRollsAndRetainsTenFiles(@TempDir Path dir) throws Exception {
        String xml;
        try (var input = getClass().getClassLoader().getResourceAsStream("logback-file.xml")) {
            assertThat(input).isNotNull();
            xml = new String(input.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("<included>", "<configuration>")
                    .replace("</included>", "</configuration>")
                    .replace(
                            "<maxFileSize>100MB</maxFileSize>",
                            "<maxFileSize>1KB</maxFileSize><checkIncrement>0 milliseconds</checkIncrement>");
        }
        var context = new LoggerContext();
        context.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        context.putProperty("CLEVER_LOG_HOME", dir.toString());
        var configurator = new JoranConfigurator();
        configurator.setContext(context);
        context.start();
        try {
            configurator.doConfigure(new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            var logger = context.getLogger("icu.funkye.clever.access");
            var async = (AsyncAppender) logger.getAppender("ACCESS_ASYNC");
            assertThat(async.isStarted()).isTrue();
            var root = context.getLogger(Logger.ROOT_LOGGER_NAME);
            var businessAsync = (AsyncAppender) root.getAppender("BUSINESS_ASYNC");
            assertThat(businessAsync.isStarted()).isTrue();
            var business = context.getLogger("business.test");
            for (int i = 0; i < 12; i++) logger.info("entry-{} {}", i, "x".repeat(1200));
            for (int i = 0; i < 12; i++) business.info("business-{} {}", i, "x".repeat(1200));
            async.stop();
            businessAsync.stop();
            try (var files = Files.list(dir)) {
                assertThat(files.map(path -> path.getFileName().toString()).toList())
                        .containsExactlyInAnyOrder("access.log", "clever.log", "history");
            }
            try (var files = Files.list(dir.resolve("history"))) {
                assertThat(files.map(path -> path.getFileName().toString()).toList())
                        .hasSize(18)
                        .contains("access.1.log", "access.9.log", "clever.1.log", "clever.9.log")
                        .doesNotContain("access.10.log", "clever.10.log");
            }
            assertThat(Files.readString(dir.resolve("access.log"))).contains("entry-11");
            assertThat(Files.readString(dir.resolve("history/access.9.log"))).contains("entry-2");
            assertThat(Files.readString(dir.resolve("clever.log")))
                    .contains("business-11")
                    .doesNotContain("entry-");
            assertThat(Files.readString(dir.resolve("history/clever.9.log"))).contains("business-2");
        } finally {
            context.stop();
        }
    }

    @Test
    void fullAsyncQueueDoesNotWaitForBlockedOutput() throws Exception {
        var context = new LoggerContext();
        context.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        context.start();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sink = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sink.setContext(context);
        sink.start();
        var async = new AsyncAppender();
        async.setContext(context);
        async.setName("test-async");
        async.setQueueSize(2);
        async.setDiscardingThreshold(0);
        async.setNeverBlock(true);
        async.setMaxFlushTime(1000);
        async.addAppender(sink);
        async.start();
        var logger = context.getLogger("test");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                async.doAppend(new LoggingEvent("test", logger, Level.INFO, "first", null, null));
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var result = executor.submit(() -> {
                    for (int i = 0; i < 10; i++) {
                        async.doAppend(new LoggingEvent("test", logger, Level.INFO, "later", null, null));
                    }
                });
                result.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        } finally {
            async.stop();
            sink.stop();
            context.stop();
        }
    }
}
