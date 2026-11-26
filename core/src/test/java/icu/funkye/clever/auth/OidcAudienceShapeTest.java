package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** RFC 7519 aud structure is checked in full before relying-party selection. */
class OidcAudienceShapeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String CLIENT = "clever-client";

    @Test
    void acceptsValidCaseSensitiveSingleAndMultipleAudiences() throws Exception {
        assertThat(OidcAuthenticator.hasAudience(json("\"clever-client\""), CLIENT))
                .isTrue();
        assertThat(OidcAuthenticator.hasAudience(json("[\"other\",\"clever-client\"]"), CLIENT))
                .isTrue();
        assertThat(OidcAuthenticator.hasAudience(json("[\"clever-client\",\"other\"]"), CLIENT))
                .isTrue();
        assertThat(OidcAuthenticator.hasAudience(json("\"CLEVER-CLIENT\""), CLIENT))
                .isFalse();
        assertThat(OidcAuthenticator.hasAudience(json("[\"other\",\"missing\"]"), CLIENT))
                .isFalse();
        // Extra audience values are still strings, including an empty string.
        assertThat(OidcAuthenticator.hasAudience(json("[\"clever-client\",\"\"]"), CLIENT))
                .isTrue();
        assertThat(OidcAuthenticator.hasAudience(json("[]"), CLIENT)).isFalse();
    }

    @Test
    void rejectsMalformedArrayEvenWhenValidAudienceComesFirst() throws Exception {
        for (String malformed : new String[] {
            "[\"clever-client\",42]",
            "[42,\"clever-client\"]",
            "[\"clever-client\",null]",
            "[\"clever-client\",{}]",
            "[\"clever-client\",[]]"
        }) {
            assertThatThrownBy(() -> OidcAuthenticator.hasAudience(json(malformed), CLIENT))
                    .as("malformed aud: %s", malformed)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("aud array");
        }
    }

    @Test
    void rejectsWrongAudienceValueTypesAndMissingClaim() throws Exception {
        assertThatThrownBy(() -> OidcAuthenticator.hasAudience(null, CLIENT))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("missing aud");
        for (String malformed : new String[] {"42", "null", "{}", "true"}) {
            assertThatThrownBy(() -> OidcAuthenticator.hasAudience(json(malformed), CLIENT))
                    .as("aud: %s", malformed)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("aud must be");
        }
    }

    private static JsonNode json(String source) throws Exception {
        return JSON.readTree(source);
    }
}
