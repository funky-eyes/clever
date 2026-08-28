package icu.funkye.clever.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class BusinessExecutorTest {
    @Test
    void rejectedSubmissionIsReportedAsExceptionalFutureInsteadOfSynchronousThrow() {
        BusinessExecutor executor = new BusinessExecutor();
        executor.close();

        CompletableFuture<String> future = executor.submit(() -> "never");
        assertThat(future.isCompletedExceptionally()).isTrue();
    }
}
