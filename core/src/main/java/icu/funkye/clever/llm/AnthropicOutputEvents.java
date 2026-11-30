package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

/** A native Messages event stream, independent of the provider wire protocol. */
interface AnthropicOutputEvents {
    byte[] project(byte[] data);

    default byte[] pending() {
        return null;
    }

    LlmStreamOutcome terminal();

    LlmUsageStore.Counts counts();

    byte[] error(boolean timeout);
}
