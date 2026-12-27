package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/** Incremental AWS event-stream decoder. It retains at most one bounded message. */
final class BedrockEventStream {
    static final String CONTENT_TYPE = "application/vnd.amazon.eventstream";
    private static final int PRELUDE = 12;
    private static final int OVERHEAD = 16;
    private static final int MAX_HEADERS = 16 * 1024;

    private final ByteBuffer prelude = ByteBuffer.allocate(PRELUDE);
    private final int limit;
    private ByteBuffer frame;

    record Event(String type, ObjectNode body) {}

    BedrockEventStream(int limit) {
        this.limit = limit;
    }

    byte[] next(ByteBuffer source) {
        if (frame == null) {
            copy(source, prelude);
            if (prelude.hasRemaining()) return null;
            int length = prelude.getInt(0);
            int headerBytes = prelude.getInt(4);
            if (length < OVERHEAD
                    || length > limit
                    || headerBytes <= 0
                    || headerBytes > MAX_HEADERS
                    || headerBytes > length - OVERHEAD
                    || prelude.getInt(8) != checksum(prelude.array(), 8)) throw Failure.provider();
            frame = ByteBuffer.allocate(length);
            frame.put(prelude.array());
            prelude.clear();
        }
        copy(source, frame);
        if (frame.hasRemaining()) return null;
        byte[] data = frame.array();
        int crcOffset = data.length - Integer.BYTES;
        if (frame.getInt(crcOffset) != checksum(data, crcOffset)) throw Failure.provider();
        frame = null;
        return data;
    }

    boolean ended() {
        return frame == null && prelude.position() == 0;
    }

    static Event event(byte[] bytes) {
        int headerBytes = ByteBuffer.wrap(bytes).getInt(4);
        var headers = decodeHeaders(ByteBuffer.wrap(bytes, PRELUDE, headerBytes));
        String type = headers.get(":event-type");
        if (!"event".equals(headers.get(":message-type"))
                || type == null
                || !"application/json".equals(headers.get(":content-type"))) throw Failure.provider();
        var payload = java.util.Arrays.copyOfRange(bytes, PRELUDE + headerBytes, bytes.length - Integer.BYTES);
        var body = OpenAiChatJson.object(payload);
        if (body == null || body.hasNonNull("error")) throw Failure.provider();
        return new Event(type, body);
    }

    private static Map<String, String> decodeHeaders(ByteBuffer headers) {
        var values = new HashMap<String, String>();
        while (headers.hasRemaining()) {
            int nameSize = Byte.toUnsignedInt(headers.get());
            if (nameSize == 0 || headers.remaining() < nameSize + 3) throw Failure.provider();
            String name = utf8(headers, nameSize);
            // Bedrock Runtime's pseudo-headers are strings under the AWS event-stream protocol.
            if (headers.get() != 7 || headers.remaining() < Short.BYTES) throw Failure.provider();
            int valueSize = Short.toUnsignedInt(headers.getShort());
            if (headers.remaining() < valueSize || values.putIfAbsent(name, utf8(headers, valueSize)) != null)
                throw Failure.provider();
        }
        return values;
    }

    private static String utf8(ByteBuffer input, int length) {
        try {
            String value = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(input.slice(input.position(), length))
                    .toString();
            input.position(input.position() + length);
            return value;
        } catch (CharacterCodingException e) {
            throw Failure.provider();
        }
    }

    private static int checksum(byte[] bytes, int length) {
        var crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }

    private static void copy(ByteBuffer source, ByteBuffer target) {
        int size = Math.min(source.remaining(), target.remaining());
        target.put(source.slice(source.position(), size));
        source.position(source.position() + size);
    }
}
