package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TraceContextTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    @Test
    void parsesCanonicalVersionZeroTraceparent() {
        TraceContext context = TraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-01", "vendor=value");

        assertThat(context).isNotNull();
        assertThat(context.traceId()).isEqualTo(TRACE_ID);
        assertThat(context.spanId()).isEqualTo(SPAN_ID);
        assertThat(context.sampled()).isTrue();
        assertThat(context.traceState()).isEqualTo("vendor=value");
        assertThat(context.traceparent()).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
    }

    @Test
    void parsesCompatibleFutureVersionAndDowngradesPropagationToVersionZero() {
        TraceContext context = TraceContext.parse("01-" + TRACE_ID + "-" + SPAN_ID + "-03-vendor-extension", null);

        assertThat(context).isNotNull();
        assertThat(context.sampled()).isTrue();
        assertThat(context.traceFlags()).isEqualTo((byte) 0x01);
        assertThat(context.traceparent()).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
    }

    @Test
    void rejectsInvalidVersionsAndFutureVersionSeparators() {
        assertThat(TraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-01-extra", null))
                .isNull();
        assertThat(TraceContext.parse("ff-" + TRACE_ID + "-" + SPAN_ID + "-01", null))
                .isNull();
        assertThat(TraceContext.parse("01-" + TRACE_ID + "-" + SPAN_ID + "-01extra", null))
                .isNull();
        assertThat(TraceContext.parse("0A-" + TRACE_ID + "-" + SPAN_ID + "-01", null))
                .isNull();
    }

    @Test
    void rejectsZeroIdsUppercaseAndMalformedInputs() {
        assertThat(TraceContext.parse("00-00000000000000000000000000000000-" + SPAN_ID + "-01", null))
                .isNull();
        assertThat(TraceContext.parse("00-" + TRACE_ID + "-0000000000000000-01", null))
                .isNull();
        assertThat(TraceContext.parse("00-4BF92F3577B34DA6A3CE929D0E0E4736-" + SPAN_ID + "-01", null))
                .isNull();
        assertThat(TraceContext.parse("not-a-traceparent", null)).isNull();
    }

    @Test
    void validatesSimpleAndMultiTenantTracestateKeys() {
        String state = "vendor=value, tenant-1@system_a=opaque/value*1";
        TraceContext context = TraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-01", state);

        assertThat(context).isNotNull();
        assertThat(context.traceState()).isEqualTo(state);
    }

    @Test
    void dropsInvalidTracestateWithoutDroppingTraceparent() {
        String[] invalidStates = {
            "a=b\r\ninjected=x",
            "A=value",
            "tenant@System=value",
            "a=value=again",
            "a=one,a=two",
            "a=value,",
            "a=",
            "a=value\u007f"
        };

        for (String state : invalidStates) {
            TraceContext context = TraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-01", state);
            assertThat(context).as(state).isNotNull();
            assertThat(context.traceState()).as(state).isNull();
        }
    }

    @Test
    void rejectsMoreThanThirtyTwoTracestateMembers() {
        StringBuilder state = new StringBuilder();
        for (int i = 0; i < 33; i++) {
            if (i > 0) state.append(',');
            state.append('a').append(i).append("=v");
        }

        TraceContext context = TraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-01", state.toString());
        assertThat(context).isNotNull();
        assertThat(context.traceState()).isNull();
    }
}
