package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheLlmTransportStreamTest {
    @Test
    void batchesDeliveriesInOrderAndReturnsCapacityOnlyAfterDrain() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        var credits = new ArrayList<Integer>();
        stream.updateCapacity(credits::add);
        assertThat(credits).hasSize(1);
        int initialCredit = credits.getFirst();
        assertThat(initialCredit).isPositive();
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();

        stream.consume(bytes("abcd"));
        stream.updateCapacity(credits::add);
        stream.consume(bytes("e"));
        stream.consume(bytes("f"));
        assertThat(credits).containsExactly(initialCredit);

        var first = stream.read(deadline);
        assertThat(first).isEqualTo(bytes("abcdef"));
        assertThat(credits).containsExactly(initialCredit, initialCredit);

        stream.consume(bytes("gh"));
        assertThat(stream.read(deadline)).isEqualTo(bytes("gh"));
        assertThat(first).isEqualTo(bytes("abcdef"));
        assertThat(credits).containsExactly(initialCredit, initialCredit);
    }

    @Test
    void rejectsDeliveryBeyondTheCombinedBatchLimitBeforeConsumingIt() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        byte[] chunk = new byte[ApacheLlmTransport.MAX_BATCH_BYTES / 2];
        chunk[0] = 42;
        stream.consume(ByteBuffer.wrap(chunk));
        stream.consume(ByteBuffer.wrap(chunk));

        var overflow = bytes("x");
        assertThatThrownBy(() -> stream.consume(overflow))
                .isInstanceOf(IOException.class)
                .hasMessage("Provider stream delivery exceeded limit");
        assertThat(overflow.position()).isZero();

        var batch = stream.read(System.nanoTime() + Duration.ofSeconds(2).toNanos());
        assertThat(batch.remaining()).isEqualTo(ApacheLlmTransport.MAX_BATCH_BYTES);
        assertThat(batch.get(0)).isEqualTo((byte) 42);
        assertThat(batch.get(chunk.length)).isEqualTo((byte) 42);
    }

    @Test
    void cancellationDropsBufferedAndLateBytesWithoutRenewingCapacity() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        var credits = new ArrayList<Integer>();
        stream.consume(bytes("buffered"));
        stream.updateCapacity(credits::add);

        stream.cancel();
        var late = bytes("late");
        stream.consume(late);
        stream.updateCapacity(credits::add);

        assertThat(late.hasRemaining()).isFalse();
        assertThat(credits).isEmpty();
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        assertThatThrownBy(() -> stream.readOrEnd(deadline))
                .isInstanceOf(IOException.class)
                .hasMessage("Provider stream closed before its terminal event");
    }

    private static ByteBuffer bytes(String value) {
        return StandardCharsets.UTF_8.encode(value);
    }
}
