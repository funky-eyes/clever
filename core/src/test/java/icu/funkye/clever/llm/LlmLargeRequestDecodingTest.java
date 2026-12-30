package icu.funkye.clever.llm;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLargeRequestDecodingTest {
    private static final String SINGLE =
            """
            {"model":"chat","max_tokens":64,"temperature":0.10000000000000000000001,
             "messages":[{"role":"user","content":"%s"}]}""";

    @Test
    void largeChatAndMessagesAllocateLessThanTheStreamingReaderAlone() {
        String turn = "context ".repeat(4000);
        var data =
                """
                {"model":"chat","max_tokens":64,"messages":[
                  {"role":"user","content":"%1$s"},
                  {"role":"assistant","content":"%1$s"},
                  {"role":"user","content":"%1$s"}]}
                """
                        .formatted(turn)
                        .getBytes(UTF_8);
        long generic = allocated(() -> OpenAiChatJson.object(data));
        long chat = allocated(() -> OpenAiChatJson.request(data));
        long messages = allocated(() -> AnthropicMessages.request(data));
        // The strings themselves need ~96 kB even with compact strings. Save at least half the
        // 8 KiB decoder buffer compared with decoding alone, after paying for the protocol checks.
        assertThat(Math.max(chat, messages))
                .as("generic=%d chat=%d messages=%d", generic, chat, messages)
                .isLessThan(generic - 4096);
    }

    private static long allocated(Supplier<Object> action) {
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat(bean.isThreadAllocatedMemoryEnabled()).isTrue();
        var results = new Object[24];
        for (int i = 0; i < results.length; i++) results[i] = action.get();
        long start = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < results.length; i++) results[i] = action.get();
        long bytes = bean.getCurrentThreadAllocatedBytes() - start;
        Reference.reachabilityFence(results);
        return bytes / results.length;
    }

    @Test
    void bothSidesOfTheBufferLimitsPreserveUnicodeEscapesAndPerProtocolNumberTypes() {
        for (int size : List.of(16383, 16384, 245760, 245761)) {
            String raw = "Résumé 你好 🐳\\n\\\"";
            String fill = "x".repeat(size - SINGLE.formatted(raw).getBytes(UTF_8).length);
            byte[] data = SINGLE.formatted(fill + raw).getBytes(UTF_8);
            var chat = OpenAiChatJson.request(data);
            var messages = AnthropicMessages.request(data).body();
            assertThat(chat.at("/messages/0/content").textValue()).isEqualTo(fill + "Résumé 你好 🐳\n\"");
            assertThat(chat).isEqualTo(OpenAiChatJson.requestObject(data));
            assertThat(messages).isEqualTo(OpenAiChatJson.object(data));
            assertThat(chat.path("temperature").decimalValue()).isEqualByComparingTo("0.10000000000000000000001");
            assertThat(messages.path("temperature").isDouble()).isTrue();
        }
    }

    @Test
    void rejectsMalformedBytesDuplicateKeysAndTrailingDataEvenNearTheEndOfLargeBodies() {
        var body = SINGLE.formatted("x".repeat(40000));
        for (var invalid : List.of(
                body + "{}",
                body + "!",
                "\ufeff" + body,
                body.replace("64", "01"),
                body.replace("\"content\":", "\"co\\u006etent\":\"first\",\"content\":"),
                "[" + body + "]")) {
            reject(invalid.getBytes(UTF_8));
        }
        reject(body.getBytes(UTF_16LE));
        for (var suffix : List.of(new byte[] {(byte) 0xff}, new byte[] {(byte) 0xc0, (byte) 0xaf}, new byte[] {
            (byte) 0xed, (byte) 0xa0, (byte) 0x80
        })) {
            byte[] invalid = body.getBytes(UTF_8);
            System.arraycopy(suffix, 0, invalid, invalid.length - 4 - suffix.length, suffix.length);
            reject(invalid);
        }
        assertThat(OpenAiChatJson.request(body.getBytes(UTF_8)).path("model").textValue())
                .isEqualTo("chat");
    }

    private static void reject(byte[] data) {
        assertThatThrownBy(() -> OpenAiChatJson.request(data)).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> AnthropicMessages.request(data)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void simultaneousDecodesCannotOverwriteAnotherRequest() throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var chat = pool.submit(() -> decodeRepeatedly(start, true));
            var messages = pool.submit(() -> decodeRepeatedly(start, false));
            chat.get(15, TimeUnit.SECONDS);
            messages.get(15, TimeUnit.SECONDS);
        }
    }

    private static Void decodeRepeatedly(CyclicBarrier start, boolean chat) throws Exception {
        String content = chat ? "chat ".repeat(19000) : "消息🦋".repeat(6000);
        byte[] data = SINGLE.formatted(content).getBytes(UTF_8);
        for (int i = 0; i < 12; i++) {
            start.await(5, TimeUnit.SECONDS);
            var body = chat
                    ? OpenAiChatJson.request(data)
                    : AnthropicMessages.request(data).body();
            assertThat(body.at("/messages/0/content").textValue()).isEqualTo(content);
        }
        return null;
    }
}
