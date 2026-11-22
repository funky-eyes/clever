package icu.funkye.clever.server;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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
