package icu.funkye.clever.llm;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmSseEventDecodingTest {
    private static final String CHAT =
            """
            {"id":"r","object":"chat.completion.chunk","created":1,"model":"private",
             "choices":[{"index":0,"delta":{"content":"你好 🐳"}}]}""";
    private static final String PING = """
            {"type":"ping","note":"你好 🐳"}""";

    @Test
    void smallChatEventsIncludingProjectionAllocateLessThanGenericParsingAlone() {
        var data = CHAT.getBytes(UTF_8);
        for (boolean includeUsage : List.of(false, true)) {
            var chunks = new OpenAiStreamChunks("alias", includeUsage);
            assertThat(allocatedBytes(() -> chunks.project(data)))
                    .isLessThan(allocatedBytes(() -> OpenAiChatJson.object(data)));
        }
    }

    @Test
    void smallMessagesEventsDoNotAllocateTheStreamDecoderBuffer() {
        var data = PING.getBytes(UTF_8);
        var events = new AnthropicMessageEvents("alias", Set.of(), null, false);
        assertThat(allocatedBytes(() -> events.project(data)))
                .isLessThan(allocatedBytes(() -> OpenAiChatJson.object(data)) - 4096);
    }

    // Compare per-thread allocation on the same JVM after first-use costs. Keep returned frames live.
    private static long allocatedBytes(Supplier<Object> action) {
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat(bean.isThreadAllocatedMemoryEnabled()).isTrue();
        Object[] results = new Object[128];
        for (int i = 0; i < results.length; i++) results[i] = action.get();
        long start = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < results.length; i++) results[i] = action.get();
        long bytes = bean.getCurrentThreadAllocatedBytes() - start;
        java.lang.ref.Reference.reachabilityFence(results);
        return bytes / results.length;
    }

    @Test
    void bothSidesOfTheSmallEventLimitRetainStrictJsonAndUtf8Validation() {
        for (int size : List.of(4096, 4097)) {
            for (boolean includeUsage : List.of(false, true)) {
                var chunks = new OpenAiStreamChunks("alias", includeUsage);
                var chat = padded(CHAT, size);
                var frame = new String(chunks.project(chat), UTF_8);
                assertThat(frame).startsWith("data: ").endsWith("\n\n");
                var chunk = OpenAiChatJson.JSON.readTree(frame.substring("data: ".length()));
                assertThat(chunk.path("model").textValue()).isEqualTo("alias");
                assertThat(chunk.at("/choices/0/delta/content").textValue()).isEqualTo("你好 🐳");
                for (var invalid : malformed(CHAT, size)) {
                    assertThatThrownBy(() -> chunks.project(invalid)).isInstanceOf(OpenAiApi.Failure.class);
                }
            }
            var events = new AnthropicMessageEvents("alias", Set.of(), null, false);
            assertThat(events.project(padded(PING, size))).isNull();
            for (var invalid : malformed(PING, size)) {
                assertThatThrownBy(() -> events.project(invalid)).isInstanceOf(OpenAiApi.Failure.class);
            }
        }
    }

    private static byte[] padded(String json, int size) {
        return (json + " ".repeat(size - json.getBytes(UTF_8).length)).getBytes(UTF_8);
    }

    private static List<byte[]> malformed(String valid, int size) {
        byte[] broken = padded(valid, size);
        broken[valid.substring(0, valid.indexOf("你")).getBytes(UTF_8).length] = (byte) 0xff;
        return List.of(
                broken, padded(valid + "{}", size), padded("{\"x\":{\"a\":1,\"a\":2}," + valid.substring(1), size));
    }
}
