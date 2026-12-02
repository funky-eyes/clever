package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.function.Consumer;

/** Parses uploaded JSON Lines as strict UTF-8, preserving the provider file's physical line boundaries. */
final class OpenAiJobJsonLines {
    static final int MAX_INPUT_BYTES = 1024 * 1024;
    static final int MAX_ROWS = 1000;

    private OpenAiJobJsonLines() {}

    static void validate(byte[] bytes, Consumer<ObjectNode> validator) {
        if (bytes.length == 0 || bytes.length > MAX_INPUT_BYTES)
            throw Failure.invalid(null, "Job input must contain between 1 byte and 1 MiB.");
        int start = 0;
        int rows = 0;
        while (start < bytes.length) {
            int end = start;
            while (end < bytes.length && bytes[end] != '\n') end++;
            if (++rows > MAX_ROWS) throw Failure.invalid(null, "Job input exceeds 1000 JSONL rows.");
            var row = OpenAiChatJson.requestObject(Arrays.copyOfRange(bytes, start, end));
            if (row == null)
                throw Failure.invalid(null, "Expected one complete UTF-8 JSON object per line of job input.");
            validator.accept(row);
            start = end + 1;
        }
    }
}
