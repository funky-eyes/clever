package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static icu.funkye.clever.llm.LlmSemanticGuardrail.Decision.ALLOW;
import static icu.funkye.clever.llm.LlmSemanticGuardrail.Decision.BLOCK;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmSemanticThresholdTest {
    private static GatewayResponse vectors(double[]... rows) {
        var json = JSON.createObjectNode().put("object", "list");
        var data = json.putArray("data");
        for (int i = 0; i < rows.length; i++) {
            var entries =
                    data.addObject().put("index", i).put("object", "embedding").putArray("embedding");
            for (double value : rows[i]) entries.add(value);
        }
        return OpenAiApi.json(200, json);
    }

    private static double score(double[] left, double[] right) {
        var rows = JSON.readTree(vectors(left, right).body()).path("data");
        var a = OpenAiEmbeddings.normalizedVector(rows.get(0), 0, 0);
        var b = OpenAiEmbeddings.normalizedVector(rows.get(1), 1, a.length);
        return OpenAiEmbeddings.cosine(a, b);
    }

    @Test
    void signedZeroNeverChangesAnOtherwiseExactMatch() {
        var a = new double[] {1, 1, -0d};
        var b = new double[] {1, 1, +0d};
        assertThat(score(a, b)).isEqualTo(1d);
        assertThat(score(b, a)).isEqualTo(1d);
    }

    @Test
    void positiveMultiplesHaveOneDirectionEvenWhenTheLengthsRoundDifferently() {
        for (int x = 1; x <= 8; x++) {
            for (int y = 1; y <= 8; y++) {
                for (int scale : new int[] {3, 7, 11}) {
                    var a = new double[] {x, -y};
                    var b = new double[] {scale * x, -scale * y};
                    assertThat(score(a, b))
                            .as("(%d,-%d) scaled by %d", x, y, scale)
                            .isEqualTo(1d);
                }
            }
        }
    }

    @Test
    void overridesTheDefaultOnlyForExamplesWithAnExplicitThreshold() {
        var routes = List.of(
                new LlmRegistry.Route("t", "model", "id", 1, "legal", 1, "http://a", 0, "openai"),
                new LlmRegistry.Route("t", "model", "id", 1, "code", 1, "http://b", 1, "openai"));
        var raw = JSON.createObjectNode()
                .put("threshold", 0.5)
                .put("embedding_model_id", "embed")
                .put("default_provider_id", "code")
                .put("failure_mode", "default");
        var examples = raw.putArray("examples");
        var legal = examples.addObject().put("text", "Legal").put("provider_id", "legal");
        examples.addObject().put("text", "Code").put("provider_id", "code");
        assertThat(LlmSemanticRouting.Settings.parse(raw).toJson()).isEqualTo(raw);
        for (var invalid : List.of("null", "false", "[]", "{}", "-0.01", "1.01", "\"0.5\"")) {
            legal.set("threshold", JSON.readTree(invalid));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> LlmSemanticRouting.Settings.parse(raw))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("Legal");
        }
        for (var invalid : new double[] {Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            legal.put("threshold", invalid);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> LlmSemanticRouting.Settings.parse(raw))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        legal.put("threshold", 0.8).put("unknown", 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LlmSemanticRouting.Settings.parse(raw))
                .isInstanceOf(IllegalArgumentException.class);
        legal.remove("unknown");
        var route = LlmSemanticRouting.Settings.parse(raw);
        assertThat(route.toJson()).isEqualTo(raw);
        assertThat(route.toString()).doesNotContain("Legal", "Code");
        var query = new double[] {1, 0};
        var orthogonal = new double[] {0, 1};
        var same = new double[] {1, 1};
        assertThat(LlmSemanticRouting.rank(route, routes, vectors(query, query, orthogonal))
                        .route())
                .isEqualTo(routes.getFirst());
        assertThat(LlmSemanticRouting.rank(
                                route, routes, vectors(query, new double[] {0.6, 0.8}, new double[] {0.4, 0.917}))
                        .route())
                .isNull();
        assertThat(LlmSemanticRouting.rank(route, routes, vectors(query, same, same))
                        .route())
                .isEqualTo(routes.getLast());
        // Legal is the stronger match, but only Code clears its threshold.
        assertThat(LlmSemanticRouting.rank(route, routes, vectors(query, same, new double[] {3, 4}))
                        .route())
                .isEqualTo(routes.getLast());
        // Inclusive threshold and eligibility still apply.
        assertThat(LlmSemanticRouting.rank(route, routes, vectors(query, new double[] {4, 3}, same))
                        .route())
                .isEqualTo(routes.getFirst());
        assertThat(LlmSemanticRouting.rank(route, List.of(routes.getLast()), vectors(query, query, same))
                        .route())
                .isEqualTo(routes.getLast());
        var secondLegal = examples.addObject()
                .put("text", "Legal two")
                .put("provider_id", "legal")
                .put("threshold", 0.8);
        assertThat(LlmSemanticRouting.rank(
                                LlmSemanticRouting.Settings.parse(raw),
                                routes,
                                vectors(query, orthogonal, orthogonal, query))
                        .route())
                .isEqualTo(routes.getFirst());
        examples.remove(2);
        legal.put("threshold", 0.0);
        assertThat(LlmSemanticRouting.rank(
                                LlmSemanticRouting.Settings.parse(raw), routes, vectors(query, orthogonal, orthogonal))
                        .route())
                .isEqualTo(routes.getFirst());
        legal.put("threshold", 1.0);
        examples.add(secondLegal.put("threshold", 1.0));
        var repeated = LlmSemanticRouting.Settings.parse(raw);
        assertThat(LlmSemanticRouting.rank(repeated, routes, vectors(query, orthogonal, orthogonal, query))
                        .route())
                .isEqualTo(routes.getFirst());
        assertThat(LlmSemanticRouting.rank(repeated, routes, vectors(query, query, query, query))
                        .route())
                .isEqualTo(routes.getFirst());
        assertThat(LlmSemanticRouting.rank(repeated, routes, vectors(query, orthogonal, query, new double[] {1, 1e-10}))
                        .route())
                .isEqualTo(routes.getLast());
    }

    @Test
    void onlyTheSameDirectionReachesOne() {
        assertThat(score(new double[] {1, 0}, new double[] {1, 1e-10})).isEqualTo(Math.nextDown(1d));
        assertThat(score(new double[] {1, 0}, new double[] {1, Float.MIN_VALUE}))
                .isLessThan(1d);
        assertThat(score(new double[] {1, -0d}, new double[] {5, +0d})).isEqualTo(1d);
        assertThat(score(new double[] {1, 1}, new double[] {3, 3})).isEqualTo(1d);
        assertThat(score(new double[] {1, -3, 2}, new double[] {7, -21, 14})).isEqualTo(1d);
        assertThat(score(new double[] {Float.MAX_VALUE, Float.MAX_VALUE}, new double[] {Float.MIN_VALUE, Float.MIN_VALUE
                }))
                .isEqualTo(1d);
        assertThat(score(new double[] {1, -1}, new double[] {-3, 3})).isNegative();
        assertThat(score(new double[] {0, 1}, new double[] {1, 0})).isZero();
        assertThat(score(new double[] {1, 0}, new double[] {4, 3})).isEqualTo(0.8);
        // The largest consecutive integral float coordinates give very close but unequal ratios.
        assertThat(score(new double[] {16777216, 16777215}, new double[] {16777215, 16777214}))
                .isLessThan(1d);
    }

    @Test
    void readsPreviouslyEncodedSharedCoordinatesWithoutChangingTheirFormat() {
        var earlier = java.nio.ByteBuffer.allocate(3 * Float.BYTES)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putFloat(0.6f)
                .putFloat(0.8f)
                .putFloat(-0.0f)
                .array();
        var cached = LlmSemanticChatCache.vector(vectors(new double[] {3, 4, -0.0d}));
        assertThat(cached.sharedBytes()).isEqualTo(earlier);
        assertThat(LlmSemanticChatCache.vector(vectors(new double[] {6, 8, +0.0d}))
                        .sharedSimilarity(earlier))
                .isEqualTo(1d);
        assertThat(LlmSemanticChatCache.vector(vectors(new double[] {6, 8, 1e-9}))
                        .sharedSimilarity(earlier))
                .isLessThan(1d);
    }

    @Test
    void routingAndCachingKeepTheirSeparateSizeLimits() {
        for (int size : List.of(3072, 3073, 8192, 8193)) {
            double[] samples = new double[size];
            samples[0] = 1;
            var reply = vectors(samples);
            var first = JSON.readTree(reply.body()).path("data").get(0);
            if (size <= 8192)
                assertThat(OpenAiEmbeddings.normalizedVector(first, 0, 0)).hasSize(size);
            else assertThat(OpenAiEmbeddings.normalizedVector(first, 0, 0)).isNull();
            if (size <= 3072)
                assertThat(LlmSemanticChatCache.vector(reply).dimensions()).isEqualTo(size);
            else assertThat(LlmSemanticChatCache.vector(reply)).isNull();
        }
    }

    @Test
    void routeSelectionPrefersAnExactVectorToARoundedTie() {
        var routes = List.of(
                new LlmRegistry.Route("t", "model", "id", 1, "a", 1, "http://a", 0, "openai"),
                new LlmRegistry.Route("t", "model", "id", 1, "b", 1, "http://b", 1, "openai"));
        var exact = new LlmSemanticRouting.Settings(
                "embed",
                1,
                "a",
                LlmSemanticRouting.FailureMode.DEFAULT,
                List.of(new LlmSemanticRouting.Example("first", "a"), new LlmSemanticRouting.Example("second", "b")));
        var query = new double[] {1, 0};
        var rounded = new double[] {1, 1e-10};
        var same = new double[] {2, 0};
        assertThat(LlmSemanticRouting.rank(exact, routes, vectors(query, rounded, same))
                        .route())
                .isEqualTo(routes.getLast());
        assertThat(LlmSemanticRouting.rank(exact, routes, vectors(query, rounded, rounded))
                        .route())
                .isNull();
        var inclusive =
                new LlmSemanticRouting.Settings("embed", Math.nextDown(1d), "a", exact.failureMode(), exact.examples());
        assertThat(LlmSemanticRouting.rank(inclusive, routes, vectors(query, rounded, rounded))
                        .route())
                .isEqualTo(routes.getFirst());
    }

    @Test
    void semanticScreeningRequiresEachAllowMatchAndGivesAnExactDenyPriority() {
        var settings = new LlmSemanticGuardrail.Settings(
                "embed",
                LlmChatGuardrails.Direction.INPUT,
                LlmChatGuardrails.Mode.ENFORCE,
                LlmChatGuardrails.InputMessages.ALL,
                List.of("deny"),
                List.of("allow"),
                1,
                1,
                1000,
                false,
                false);
        var a = new double[] {1, 0};
        var near = new double[] {1, 1e-10};
        var same = new double[] {12, -0d};
        var b = new double[] {0, 2};
        assertThat(LlmSemanticGuardrail.classify(settings, 3, vectors(near, a, same)))
                .isEqualTo(ALLOW);
        assertThat(LlmSemanticGuardrail.classify(settings, 3, vectors(a, a, same)))
                .isEqualTo(BLOCK);
        assertThat(LlmSemanticGuardrail.classify(settings, 3, vectors(b, a, same)))
                .isEqualTo(ALLOW);
        assertThat(LlmSemanticGuardrail.classify(settings, 4, vectors(b, a, same, near)))
                .isEqualTo(BLOCK);
        assertThat(LlmSemanticGuardrail.classify(settings, 3, vectors(b, new double[] {1, 1}, new double[] {3, 3})))
                .isEqualTo(ALLOW);
    }
}
