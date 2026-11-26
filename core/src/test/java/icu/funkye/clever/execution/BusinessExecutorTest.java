package icu.funkye.clever.execution;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class BusinessExecutorTest {
    @Test
    void rejectedSubmissionIsReportedAsExceptionalFutureInsteadOfSynchronousThrow() {
        BusinessExecutor executor = new BusinessExecutor();
        executor.close();

        CompletableFuture<String> future = executor.submit(() -> "never");
        assertThat(future.isCompletedExceptionally()).isTrue();
    }
}
