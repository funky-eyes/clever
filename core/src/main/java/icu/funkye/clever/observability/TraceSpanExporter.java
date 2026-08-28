package icu.funkye.clever.observability;

/** Best-effort span sink. Implementations must not surface export failures into business request handling. */
public interface TraceSpanExporter extends AutoCloseable {
    void export(SpanData span);

    @Override
    default void close() {}
}
