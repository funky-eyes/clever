package icu.funkye.clever.llm;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Parse SSE on bytes. Decode UTF-8 only once the complete data fields have arrived. */
final class OpenAiSseDecoder {
    private final int limit;
    private byte[] buf;
    private int count;
    private int lineStart;
    private int dataLength;
    private int eventBytes;
    private boolean skipLf;
    private boolean hasData;

    OpenAiSseDecoder(int limit) {
        buf = new byte[Math.min(512, limit)];
        this.limit = limit;
    }

    byte[] next(ByteBuffer input) {
        while (input.hasRemaining()) {
            byte b = input.get();
            if (skipLf) {
                skipLf = false;
                if (b == '\n') {
                    if (eventBytes != 0 && ++eventBytes > limit) throw OpenAiApi.Failure.provider();
                    continue;
                }
            }
            if (++eventBytes > limit) throw OpenAiApi.Failure.provider();
            if (b != '\n' && b != '\r') {
                int start = input.position() - 1;
                int end = input.position();
                while (end < input.limit() && input.get(end) != '\r' && input.get(end) != '\n') end++;
                int length = end - start;
                if (length - 1 > limit - eventBytes) throw OpenAiApi.Failure.provider();
                eventBytes += length - 1;
                if (length > buf.length - count)
                    buf = Arrays.copyOf(buf, Math.min(limit, Math.max(count + length, buf.length * 2)));
                input.get(start, buf, count, length);
                input.position(end);
                count += length;
                continue;
            }
            skipLf = b == '\r';
            if (count == lineStart) {
                byte[] event = hasData ? Arrays.copyOf(buf, dataLength) : null;
                dataLength = count = lineStart = eventBytes = 0;
                hasData = false;
                if (event != null) return event;
            } else {
                finishLine();
            }
        }
        return null;
    }

    boolean hasIncompleteEvent() {
        return hasData || count > lineStart;
    }

    private void finishLine() {
        int n = count - lineStart;
        if (n >= 4
                && buf[lineStart] == 'd'
                && buf[lineStart + 1] == 'a'
                && buf[lineStart + 2] == 't'
                && buf[lineStart + 3] == 'a'
                && (n == 4 || buf[lineStart + 4] == ':')) {
            int start = Math.min(count, lineStart + 5);
            if (start < count && buf[start] == ' ') start++;
            if (hasData) buf[dataLength++] = '\n';
            System.arraycopy(buf, start, buf, dataLength, count - start);
            dataLength += count - start;
            hasData = true;
        }
        count = lineStart = dataLength;
    }
}
