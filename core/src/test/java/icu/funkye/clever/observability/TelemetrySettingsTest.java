package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelemetrySettingsTest {
    @Test
    void explicitCleverEndpointWinsOverOtelEndpoints() {
        TelemetrySettings settings = TelemetrySettings.from(Map.of(
                "CLEVER_OTEL_ENABLED", "true",
                "CLEVER_OTEL_TRACES_ENDPOINT", "https://collector.example/custom/traces",
                "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "https://ignored.example/v1/traces",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "https://ignored-base.example"));

        assertThat(settings.tracesEndpoint().toString()).isEqualTo("https://collector.example/custom/traces");
    }

    @Test
    void appendsTraceSignalPathToOtlpBaseWithoutDoubleEncoding() {
        TelemetrySettings settings = TelemetrySettings.from(Map.of(
                "CLEVER_OTEL_ENABLED", "true",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "https://collector.example/tenant%2Fone"));

        assertThat(settings.tracesEndpoint().toASCIIString())
                .isEqualTo("https://collector.example/tenant%2Fone/v1/traces");
    }

    @Test
    void disabledTracingIgnoresUnrelatedBrokenOtelEnvironment() {
        TelemetrySettings settings = TelemetrySettings.from(Map.of(
                "CLEVER_OTEL_ENABLED", "false",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "not a uri",
                "CLEVER_OTEL_TRACE_SAMPLE_RATIO", "not-a-number"));

        assertThat(settings.enabled()).isFalse();
    }

    @Test
    void rejectsCredentialsAndQueryParametersInExporterEndpoint() {
        assertThatThrownBy(() -> TelemetrySettings.from(Map.of(
                        "CLEVER_OTEL_ENABLED", "true",
                        "CLEVER_OTEL_TRACES_ENDPOINT", "https://user:password@collector.example/v1/traces")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TelemetrySettings.from(Map.of(
                        "CLEVER_OTEL_ENABLED", "true",
                        "CLEVER_OTEL_TRACES_ENDPOINT", "https://collector.example/v1/traces?token=secret")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void traceSpecificHeadersOverrideCommonHeadersAndArePercentDecoded() {
        TelemetrySettings settings = TelemetrySettings.from(Map.of(
                "CLEVER_OTEL_ENABLED", "true",
                "OTEL_EXPORTER_OTLP_HEADERS", "authorization=ignored",
                "OTEL_EXPORTER_OTLP_TRACES_HEADERS", "authorization=Bearer%20trace-token,x-tenant=a+b"));

        assertThat(settings.headers())
                .containsEntry("authorization", "Bearer trace-token")
                .containsEntry("x-tenant", "a+b")
                .doesNotContainValue("ignored");
    }

    @Test
    void rejectsStructuralOrHeaderInjectionValues() {
        assertThatThrownBy(() -> TelemetrySettings.from(
                        Map.of("CLEVER_OTEL_ENABLED", "true", "CLEVER_OTEL_HEADERS", "content-type=text/plain")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TelemetrySettings.from(Map.of(
                        "CLEVER_OTEL_ENABLED",
                        "true",
                        "CLEVER_OTEL_HEADERS",
                        "authorization=Bearer%0d%0aX-Evil%3Ayes")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void supportsOnlyTheImplementedHttpJsonProtocolAndOptionalGzip() {
        TelemetrySettings settings = TelemetrySettings.from(Map.of(
                "CLEVER_OTEL_ENABLED", "true",
                "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "http/json",
                "OTEL_EXPORTER_OTLP_TRACES_COMPRESSION", "gzip"));
        assertThat(settings.gzip()).isTrue();

        assertThatThrownBy(() -> TelemetrySettings.from(
                        Map.of("CLEVER_OTEL_ENABLED", "true", "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "grpc")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http/json");
    }
}
