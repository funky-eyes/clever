package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenApiToolImportServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final OpenApiToolImportService service = new OpenApiToolImportService();

    @Test
    void mapsOpenApi31ParametersBodySchemasSecurityAndOutput() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "openapi":"3.1.0",
                  "info":{"title":"Pets","version":"1"},
                  "servers":[{"url":"https://api.example.com/v1"}],
                  "components":{
                    "schemas":{
                      "PetCreate":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]},
                      "Pet":{"allOf":[{"$ref":"#/components/schemas/PetCreate"},{"type":"object","properties":{"id":{"type":"string"}}}]}
                    },
                    "securitySchemes":{"apiKey":{"type":"apiKey","in":"query","name":"api_key"}}
                  },
                  "security":[{"apiKey":[]}],
                  "paths":{
                    "/pets/{pet-id}":{
                      "parameters":[{"name":"pet-id","in":"path","required":true,"schema":{"type":"string"}}],
                      "post":{
                        "operationId":"createPet",
                        "summary":"Create pet",
                        "parameters":[
                          {"name":"pet-id","in":"query","schema":{"type":"string"}},
                          {"name":"X-Request-Id","in":"header","schema":{"type":"string"}},
                          {"name":"session","in":"cookie","schema":{"type":"string"}}
                        ],
                        "requestBody":{"required":true,"content":{"application/json":{"schema":{"$ref":"#/components/schemas/PetCreate"}}}},
                        "responses":{"201":{"description":"created","content":{"application/json":{"schema":{"$ref":"#/components/schemas/Pet"}}}}}
                      }
                    }
                  }
                }
                """);

        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        assertThat(result.tools()).hasSize(1);
        var tool = result.tools().getFirst();
        assertThat(tool.name()).isEqualTo("createPet");
        assertThat(tool.url()).isEqualTo("https://api.example.com/v1/pets/{pet-id}");
        assertThat(tool.pathTemplate()).isEqualTo("/pets/{pet-id}");
        assertThat(tool.queryMapping().path("query_pet-id").path("name").asText())
                .isEqualTo("pet-id");
        assertThat(tool.queryMapping().path("query_pet-id").path("style").asText())
                .isEqualTo("form");
        assertThat(tool.headerMapping().path("X-Request-Id").path("name").asText())
                .isEqualTo("X-Request-Id");
        assertThat(tool.cookieMapping().path("session").path("name").asText()).isEqualTo("session");
        assertThat(tool.bodyMode()).isEqualTo("json");
        assertThat(tool.bodyArgument()).isEqualTo("body");
        assertThat(tool.inputSchema()
                        .path("properties")
                        .path("body")
                        .path("$ref")
                        .asText())
                .isEqualTo("#/$defs/PetCreate");
        assertThat(tool.inputSchema()
                        .path("$defs")
                        .path("Pet")
                        .path("allOf")
                        .get(0)
                        .path("$ref")
                        .asText())
                .isEqualTo("#/$defs/PetCreate");
        assertThat(tool.outputSchema().path("$ref").asText()).isEqualTo("#/$defs/Pet");
        assertThat(tool.authType()).isEqualTo("api_key");
        assertThat(tool.authConfig().path("in").asText()).isEqualTo("query");
        assertThat(tool.enabled()).isFalse();
        assertThat(result.warnings()).anyMatch(v -> v.contains("requires an API key value"));
    }

    @Test
    void authOverrideMakesImportedSecuredToolUsableWithoutLeakingIntoPreviewShape() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.0.3","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{"bearer":{"type":"http","scheme":"bearer"}}},
                 "security":[{"bearer":[]}],"paths":{"/me":{"get":{"operationId":"me","responses":{"200":{"description":"ok"}}}}}}
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("bearer")
                .put("auth_type", "bearer")
                .putObject("auth_config")
                .put("token", "secret");
        var options = new OpenApiToolImportService.Options(null, "corp", false, overrides, null, 2500L, true);

        var tool = service.generate(document, options).tools().getFirst();
        assertThat(tool.name()).isEqualTo("corp_me");
        assertThat(tool.enabled()).isTrue();
        assertThat(tool.authConfig().path("token").asText()).isEqualTo("secret");
        assertThat(tool.timeoutMs()).isEqualTo(2500L);
    }

    @Test
    void parsesYamlAndMapsSwagger20FormData() {
        JsonNode document = service.parse(
                """
                swagger: '2.0'
                info:
                  title: Upload
                  version: '1'
                schemes: [https]
                host: api.example.com
                basePath: /v2
                consumes: [application/x-www-form-urlencoded]
                paths:
                  /submit:
                    post:
                      operationId: submit
                      parameters:
                        - {name: q, in: formData, required: true, type: string}
                      responses:
                        '200': {description: ok, schema: {type: object}}
                """,
                "application/yaml");

        var tool = service.generate(document, OpenApiToolImportService.Options.defaults())
                .tools()
                .getFirst();
        assertThat(tool.url()).isEqualTo("https://api.example.com/v2/submit");
        assertThat(tool.bodyMode()).isEqualTo("form");
        assertThat(tool.inputSchema()
                        .path("properties")
                        .path("body")
                        .path("properties")
                        .path("q")
                        .path("type")
                        .asText())
                .isEqualTo("string");
    }

    @Test
    void rejectsDuplicateKeysInJsonRootAndNestedOperationSecurity() {
        for (String raw : java.util.List.of(
                """
                {"openapi":"3.1.0","openapi":"3.0.3","paths":{}}
                """,
                """
                {"openapi":"3.1.0","paths":{"/payments":{"post":{
                   "security":[{"apiKey":[]}],"security":[],"responses":{"200":{"description":"ok"}}
                }}}}
                """)) {
            assertThatThrownBy(() -> service.parse(raw, "application/json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not valid JSON/YAML");
        }
    }

    @Test
    void rejectsDuplicateKeysInYamlRootAndNestedOperationSecurity() {
        for (String raw : java.util.List.of(
                """
                openapi: '3.1.0'
                paths: {}
                paths: {}
                """,
                """
                openapi: '3.1.0'
                paths:
                  /payments:
                    post:
                      security: [{apiKey: []}]
                      security: []
                      responses:
                        '200': {description: ok}
                """)) {
            assertThatThrownBy(() -> service.parse(raw, "application/yaml"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not valid JSON/YAML");
        }
    }

    @Test
    void rejectsTrailingJsonValuesAndMultipleYamlDocuments() {
        for (String raw : java.util.List.of(
                "{\"openapi\":\"3.1.0\",\"paths\":{}} {\"openapi\":\"3.0.3\",\"paths\":{}}",
                "{\"openapi\":\"3.1.0\",\"paths\":{}} true")) {
            assertThatThrownBy(() -> service.parse(raw, "application/json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not valid JSON/YAML");
        }
        String multiYaml =
                """
                ---
                openapi: '3.1.0'
                paths: {}
                ---
                openapi: '3.0.3'
                paths: {}
                """;
        assertThatThrownBy(() -> service.parse(multiYaml, "application/x-yaml"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid JSON/YAML");
    }

    @Test
    void acceptsNormalSingleDocumentsWithOrWithoutYamlMarkers() {
        String yaml =
                """
                ---
                openapi: '3.1.0'
                paths: {}
                ...
                """;
        assertThat(service.parse(yaml, "application/yaml").path("openapi").asText())
                .isEqualTo("3.1.0");
        assertThat(service.parse("openapi: '3.0.3'\npaths: {}\n", null)
                        .path("openapi")
                        .asText())
                .isEqualTo("3.0.3");
        assertThat(service.parse("{\"openapi\":\"3.1.0\",\"paths\":{}}", "application/json")
                        .path("openapi")
                        .asText())
                .isEqualTo("3.1.0");
    }

    @Test
    void externalRefsAreNeverFetched() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "paths":{"/x":{"get":{"operationId":"x","parameters":[{"$ref":"https://evil.example/parameter.json"}],"responses":{"200":{"description":"ok"}}}}}}
                """);
        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        assertThat(result.warnings()).anyMatch(v -> v.contains("external $ref"));
        assertThat(result.tools()).hasSize(1);
    }

    @Test
    void rejectsRelativeServerWithoutExplicitBaseUrl() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"/api"}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        assertThat(result.tools()).isEmpty();
        assertThat(result.warnings()).anyMatch(v -> v.contains("base_url override"));

        var options =
                new OpenApiToolImportService.Options("https://api.example.com/base", "", false, null, null, null, true);
        assertThat(service.generate(document, options).tools().getFirst().url())
                .isEqualTo("https://api.example.com/base/x");
    }

    @Test
    void resolvesRelativeAndDefaultServersAgainstRemoteDocumentUri() throws Exception {
        JsonNode relative = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"../api"}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        var relativeOptions = new OpenApiToolImportService.Options(
                null,
                "",
                false,
                null,
                null,
                null,
                true,
                2048,
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                "https://spec.example.com/docs/openapi.json");
        assertThat(service.generate(relative, relativeOptions)
                        .tools()
                        .getFirst()
                        .url())
                .isEqualTo("https://spec.example.com/api/x");

        JsonNode defaultServer = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},
                 "paths":{"/health":{"get":{"operationId":"health","responses":{"200":{"description":"ok"}}}}}}
                """);
        var defaultOptions = new OpenApiToolImportService.Options(
                null,
                "",
                false,
                null,
                null,
                null,
                true,
                2048,
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                "https://api.example.com/spec/openapi.json");
        assertThat(service.generate(defaultServer, defaultOptions)
                        .tools()
                        .getFirst()
                        .url())
                .isEqualTo("https://api.example.com/health");
    }

    @Test
    void doesNotFallBackToRootServerWhenMoreSpecificRelativeServerCannotBeResolved() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://root.example.com"}],
                 "paths":{"/x":{"get":{"operationId":"x","servers":[{"url":"/operation"}],
                 "responses":{"200":{"description":"ok"}}}}}}
                """);
        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        assertThat(result.tools()).isEmpty();
        assertThat(result.warnings()).anyMatch(v -> v.contains("Relative OpenAPI server URL '/operation'"));
    }

    @Test
    void rejectsPathologicallyDeepDocumentsBeforeRecursiveNormalization() {
        StringBuilder json = new StringBuilder("{\"openapi\":\"3.1.0\",\"paths\":{},\"x\":");
        for (int i = 0; i < 300; i++) json.append("{\"x\":");
        json.append("null");
        for (int i = 0; i < 300; i++) json.append('}');
        json.append('}');
        assertThatThrownBy(() -> service.parse(json.toString(), "application/json"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nesting depth");
    }

    @Test
    void complexityGuardAllowsSharedNodesButRejectsActualCycles() {
        ObjectNode shared = JSON.createObjectNode().put("type", "string");
        ObjectNode dag = JSON.createObjectNode();
        dag.set("left", shared);
        dag.set("right", shared);
        OpenApiToolImportService.validateDocumentComplexity(dag);

        ObjectNode cycle = JSON.createObjectNode();
        cycle.set("self", cycle);
        assertThatThrownBy(() -> OpenApiToolImportService.validateDocumentComplexity(cycle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cyclic");
    }

    @Test
    void rejectsUnsupportedDocumentVersion() throws Exception {
        JsonNode document = JSON.readTree("{\"openapi\":\"2.0\",\"paths\":{}}");
        assertThatThrownBy(() -> service.generate(document, OpenApiToolImportService.Options.defaults()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OpenAPI 3.0/3.1");
    }

    @Test
    void stripsExternalSchemaRefsSoMcpClientsCannotDereferenceThem() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"schemas":{"Unsafe":{"type":"object","properties":{"remote":{"$ref":"https://evil.example/schema.json"}}}}},
                 "paths":{"/x":{"post":{"operationId":"x","requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Unsafe"}}}},
                 "responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"$ref":"https://evil.example/output.json"}}}}}}}}}
                """);

        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        var tool = result.tools().getFirst();
        assertThat(tool.inputSchema().toString()).doesNotContain("evil.example");
        assertThat(tool.outputSchema().toString()).doesNotContain("evil.example");
        assertThat(result.warnings()).anyMatch(v -> v.contains("schema $ref") && v.contains("omitted"));
    }

    @Test
    void keepsOnlyTransitivelyReferencedDefinitionsAndPreservesQuerySerialization() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"schemas":{
                   "Used":{"type":"object","properties":{"nested":{"$ref":"#/components/schemas/Nested"}}},
                   "Nested":{"type":"string"},
                   "Unused":{"type":"object","properties":{"large":{"type":"string"}}}
                 }},
                 "paths":{"/x":{"get":{"operationId":"x","parameters":[
                   {"name":"filter","in":"query","style":"deepObject","explode":true,"schema":{"$ref":"#/components/schemas/Used"}}
                 ],"responses":{"200":{"description":"ok"}}}}}}
                """);

        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        var defs = result.tools().getFirst().inputSchema().path("$defs");
        assertThat(defs.has("Used")).isTrue();
        assertThat(defs.has("Nested")).isTrue();
        assertThat(defs.has("Unused")).isFalse();
        assertThat(result.tools()
                        .getFirst()
                        .queryMapping()
                        .path("filter")
                        .path("style")
                        .asText())
                .isEqualTo("deepObject");
        assertThat(result.tools()
                        .getFirst()
                        .queryMapping()
                        .path("filter")
                        .path("explode")
                        .asBoolean())
                .isTrue();
    }

    @Test
    void securityAlternativesHonorAnonymousAndUsableLaterOrBranches() throws Exception {
        JsonNode anonymousAlternative = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{"key":{"type":"apiKey","in":"header","name":"X-Key"}}},
                 "security":[{"key":[]},{}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        assertThat(service.generate(anonymousAlternative, OpenApiToolImportService.Options.defaults())
                        .tools()
                        .getFirst()
                        .enabled())
                .isTrue();

        JsonNode twoSecuredAlternatives = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{
                   "key":{"type":"apiKey","in":"header","name":"X-Key"},
                   "bearer":{"type":"http","scheme":"bearer"}}},
                 "security":[{"key":[]},{"bearer":[]}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("bearer")
                .put("auth_type", "bearer")
                .putObject("auth_config")
                .put("token", "secret");
        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var tool = service.generate(twoSecuredAlternatives, options).tools().getFirst();
        assertThat(tool.enabled()).isTrue();
        assertThat(tool.authType()).isEqualTo("bearer");
    }

    @Test
    void malformedOrOpenAuthOverrideCannotFailOpenSecuredOperation() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{"key":{"type":"apiKey","in":"header","name":"X-Key"}}},
                 "security":[{"key":[]}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        ObjectNode missingType = JSON.createObjectNode();
        missingType.putObject("key").putObject("auth_config").put("value", "secret");
        var missing = service.generate(
                document, new OpenApiToolImportService.Options(null, "", false, missingType, null, null, true));
        assertThat(missing.tools().getFirst().enabled()).isFalse();
        assertThat(missing.warnings()).anyMatch(v -> v.contains("missing auth_type"));

        ObjectNode open = JSON.createObjectNode();
        open.putObject("key").put("auth_type", "open");
        var downgraded = service.generate(
                document, new OpenApiToolImportService.Options(null, "", false, open, null, null, true));
        assertThat(downgraded.tools().getFirst().enabled()).isFalse();
        assertThat(downgraded.warnings()).anyMatch(v -> v.contains("cannot downgrade"));
    }

    @Test
    void normalizesOpenApi30NullableAndExclusiveBoundsToJsonSchema() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.0.3","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"schemas":{"Maybe":{"nullable":true,"$ref":"#/components/schemas/Value"},
                 "Value":{"type":"number","minimum":1,"exclusiveMinimum":true}}},
                 "paths":{"/x":{"post":{"operationId":"x","requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Maybe"}}}},
                 "responses":{"200":{"description":"ok"}}}}}}
                """);
        var tool = service.generate(document, OpenApiToolImportService.Options.defaults())
                .tools()
                .getFirst();
        JsonNode maybe = tool.inputSchema().path("$defs").path("Maybe");
        assertThat(maybe.path("anyOf").isArray()).isTrue();
        assertThat(maybe.path("anyOf").get(1).path("type").asText()).isEqualTo("null");
        JsonNode value = tool.inputSchema().path("$defs").path("Value");
        assertThat(value.path("exclusiveMinimum").asInt()).isEqualTo(1);
        assertThat(value.has("minimum")).isFalse();
    }

    @Test
    void preservesRequestBodyEncodingMetadataForFormExecution() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "paths":{"/x":{"post":{"operationId":"x","requestBody":{"content":{
                   "application/x-www-form-urlencoded":{
                     "schema":{"type":"object","properties":{"tags":{"type":"array","items":{"type":"string"}}}},
                     "encoding":{"tags":{"style":"pipeDelimited","explode":false}}
                   }}},"responses":{"200":{"description":"ok"}}}}}}
                """);
        var body = service.generate(document, OpenApiToolImportService.Options.defaults())
                .tools()
                .getFirst()
                .inputSchema()
                .path("properties")
                .path("body");
        assertThat(body.path("x-clever-openapi-encoding")
                        .path("tags")
                        .path("style")
                        .asText())
                .isEqualTo("pipeDelimited");
        assertThat(body.path("x-clever-openapi-encoding")
                        .path("tags")
                        .path("explode")
                        .asBoolean())
                .isFalse();
    }

    @Test
    void addsExplicitDefaultEncodingForFormAndMultipartBodies() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"schemas":{"Form":{"type":"object","properties":{
                   "prefs":{"type":"object","properties":{"theme":{"type":"string"}}},
                   "tags":{"type":"array","items":{"type":"string"}},
                   "file":{"type":"string","format":"binary"}}}}},
                 "paths":{
                   "/form":{"post":{"operationId":"form","requestBody":{"content":{
                     "application/x-www-form-urlencoded":{"schema":{"$ref":"#/components/schemas/Form"}}}},
                     "responses":{"200":{"description":"ok"}}}},
                   "/upload":{"post":{"operationId":"upload","requestBody":{"content":{
                     "multipart/form-data":{"schema":{"$ref":"#/components/schemas/Form"}}}},
                     "responses":{"200":{"description":"ok"}}}}
                 }}
                """);
        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        var form = result.tools().stream()
                .filter(v -> v.name().equals("form"))
                .findFirst()
                .orElseThrow();
        JsonNode formEncoding =
                form.inputSchema().path("properties").path("body").path("x-clever-openapi-encoding");
        assertThat(formEncoding.path("prefs").path("style").asText()).isEqualTo("form");
        assertThat(formEncoding.path("prefs").path("explode").asBoolean()).isTrue();

        var upload = result.tools().stream()
                .filter(v -> v.name().equals("upload"))
                .findFirst()
                .orElseThrow();
        JsonNode multipart =
                upload.inputSchema().path("properties").path("body").path("x-clever-openapi-encoding");
        assertThat(multipart.path("prefs").path("content_type").asText()).isEqualTo("application/json");
        assertThat(multipart.path("tags").path("content_type").asText()).isEqualTo("text/plain");
        assertThat(multipart.path("file").path("content_type").asText()).isEqualTo("application/octet-stream");
    }

    @Test
    void rejectsCredentialBearingServerUrlsAndIgnoresProtectedHeaderParameters() throws Exception {
        JsonNode badServer = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},
                 "servers":[{"url":"https://user:secret@api.example.com"}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        assertThatThrownBy(() -> service.generate(badServer, OpenApiToolImportService.Options.defaults()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OpenAPI server URL");

        JsonNode protectedHeader = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "paths":{"/x":{"get":{"operationId":"x","parameters":[
                   {"name":"Authorization","in":"header","schema":{"type":"string"}},
                   {"name":"Accept-Encoding","in":"header","schema":{"type":"string"}},
                   {"name":"X-Safe","in":"header","schema":{"type":"string"}}],
                   "responses":{"200":{"description":"ok"}}}}}}
                """);
        var result = service.generate(protectedHeader, OpenApiToolImportService.Options.defaults());
        var tool = result.tools().getFirst();
        assertThat(tool.headerMapping().has("Authorization")).isFalse();
        assertThat(tool.headerMapping().has("Accept-Encoding")).isFalse();
        assertThat(tool.headerMapping().has("X-Safe")).isTrue();
        assertThat(result.warnings()).anyMatch(v -> v.contains("protected header") && v.contains("Authorization"));
    }

    @Test
    void supportsAndSecurityAsCompositeAuthWhenEverySchemeIsConfigured() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{
                   "key":{"type":"apiKey","in":"query","name":"api_key"},
                   "bearer":{"type":"http","scheme":"bearer"}
                 }},
                 "security":[{"key":[],"bearer":[]}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("key")
                .put("auth_type", "api_key")
                .putObject("auth_config")
                .put("in", "query")
                .put("name", "api_key")
                .put("value", "k1");
        overrides
                .putObject("bearer")
                .put("auth_type", "bearer")
                .putObject("auth_config")
                .put("token", "t1");

        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var tool = service.generate(document, options).tools().getFirst();

        assertThat(tool.authType()).isEqualTo("composite");
        assertThat(tool.enabled()).isTrue();
        assertThat(tool.authConfig().path("schemes")).hasSize(2);
        assertThat(tool.authConfig().path("schemes").get(0).path("scheme").asText())
                .isEqualTo("key");
        assertThat(tool.authConfig().path("schemes").get(1).path("scheme").asText())
                .isEqualTo("bearer");
    }

    @Test
    void failsClosedWhenAndSecurityNeedsTwoAuthorizationSchemes() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{
                   "basic":{"type":"http","scheme":"basic"},
                   "bearer":{"type":"http","scheme":"bearer"}
                 }},
                 "security":[{"basic":[],"bearer":[]}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("basic")
                .put("auth_type", "basic")
                .putObject("auth_config")
                .put("username", "u")
                .put("password", "p");
        overrides
                .putObject("bearer")
                .put("auth_type", "bearer")
                .putObject("auth_config")
                .put("token", "t1");

        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var result = service.generate(document, options);

        assertThat(result.tools().getFirst().authType()).isEqualTo("composite");
        assertThat(result.tools().getFirst().enabled()).isFalse();
        assertThat(result.warnings()).anyMatch(v -> v.contains("multiple Authorization-header schemes"));
    }

    @Test
    void reimportPreservesConfiguredCompositeSecretsBySecuritySchemeName() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "components":{"securitySchemes":{
                   "key":{"type":"apiKey","in":"query","name":"api_key"},
                   "bearer":{"type":"http","scheme":"bearer"}
                 }},
                 "security":[{"key":[],"bearer":[]}],
                 "paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"}}}}}}
                """);
        var definition = service.generate(document, OpenApiToolImportService.Options.defaults())
                .tools()
                .getFirst();
        var configured = JSON.createObjectNode();
        var schemes = configured.putArray("schemes");
        schemes.addObject()
                .put("scheme", "key")
                .put("auth_type", "api_key")
                .putObject("auth_config")
                .put("in", "query")
                .put("name", "old_name")
                .put("value", "secret-key");
        schemes.addObject()
                .put("scheme", "bearer")
                .put("auth_type", "bearer")
                .putObject("auth_config")
                .put("token", "secret-token");
        var existing = new LocalToolRecord(
                "id",
                "x",
                null,
                "https://api.example.com/x",
                "GET",
                null,
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                JSON.createArrayNode(),
                "composite",
                configured,
                null,
                5000L,
                true,
                icu.funkye.clever.registry.Visibility.PRIVATE,
                null,
                "owner",
                1,
                1,
                1);

        JsonNode merged = LocalCatalogManagementApi.mergeAuthConfig(existing, definition);

        assertThat(merged.path("schemes")
                        .get(0)
                        .path("auth_config")
                        .path("name")
                        .asText())
                .isEqualTo("api_key");
        assertThat(merged.path("schemes")
                        .get(0)
                        .path("auth_config")
                        .path("value")
                        .asText())
                .isEqualTo("secret-key");
        assertThat(merged.path("schemes")
                        .get(1)
                        .path("auth_config")
                        .path("token")
                        .asText())
                .isEqualTo("secret-token");
        assertThat(LocalCatalogManagementApi.hasUsableAuth("composite", merged)).isTrue();
    }

    @Test
    void includeDeprecatedImportsButMarksOperationPermanentlyDisabledBySpec() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "paths":{"/legacy":{"get":{"operationId":"legacy","deprecated":true,"responses":{"200":{"description":"ok"}}}}}}
                """);
        var options = new OpenApiToolImportService.Options(null, "", true, null, null, null, true);
        var tool = service.generate(document, options).tools().getFirst();

        assertThat(tool.enabled()).isFalse();
        assertThat(tool.annotations().path("x-clever-openapi-deprecated").asBoolean())
                .isTrue();
    }

    @Test
    void filtersLargeSpecsByOperationSelectorsAndTags() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {"openapi":"3.1.0","info":{"title":"x","version":"1"},"servers":[{"url":"https://api.example.com"}],
                 "paths":{
                   "/pets":{"get":{"operationId":"listPets","tags":["pets"],"responses":{"200":{"description":"ok"}}}},
                   "/admin":{"get":{"operationId":"adminStats","tags":["admin"],"responses":{"200":{"description":"ok"}}}},
                   "/health":{"get":{"tags":["ops"],"responses":{"200":{"description":"ok"}}}}
                 }}
                """);
        var options = new OpenApiToolImportService.Options(
                null,
                "",
                false,
                null,
                null,
                null,
                true,
                2048,
                java.util.Set.of("listPets", "GET /health"),
                java.util.Set.of(),
                java.util.Set.of("pets", "ops"),
                java.util.Set.of("admin"));

        var result = service.generate(document, options);

        assertThat(result.tools())
                .extracting(OpenApiToolImportService.ToolDefinition::name)
                .containsExactlyInAnyOrder("listPets", "get_health");
    }

    @Test
    void mapsOAuthClientCredentialsTokenUrlAndRequiredScopesFailClosedUntilConfigured() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "openapi":"3.1.0",
                  "info":{"title":"machine-api","version":"1"},
                  "servers":[{"url":"https://api.example.com/v1/"}],
                  "components":{"securitySchemes":{"machine":{
                    "type":"oauth2",
                    "flows":{"clientCredentials":{
                      "tokenUrl":"../oauth/token",
                      "scopes":{"read":"Read access","write":"Write access"}
                    }}
                  }}},
                  "paths":{"/items":{"get":{
                    "operationId":"listItems",
                    "security":[{"machine":["read"]}],
                    "responses":{"200":{"description":"ok"}}
                  }}}
                }
                """);

        var result = service.generate(document, OpenApiToolImportService.Options.defaults());
        var tool = result.tools().getFirst();

        assertThat(tool.authType()).isEqualTo("oauth_client_credentials");
        assertThat(tool.authConfig().path("token_url").asText()).isEqualTo("https://api.example.com/oauth/token");
        assertThat(tool.authConfig().path("scopes")).hasSize(1);
        assertThat(tool.authConfig().path("scopes").get(0).asText()).isEqualTo("read");
        assertThat(tool.enabled()).isFalse();
        assertThat(result.warnings()).anyMatch(v -> v.contains("client credentials") && v.contains("machine"));
    }

    @Test
    void oauthClientCredentialsOverrideMergesSecretsOntoSpecMetadata() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "openapi":"3.1.0","info":{"title":"machine-api","version":"1"},
                  "servers":[{"url":"https://api.example.com/v1/"}],
                  "components":{"securitySchemes":{"machine":{"type":"oauth2","flows":{"clientCredentials":{
                    "tokenUrl":"../oauth/token","scopes":{"read":"Read access"}
                  }}}}},
                  "paths":{"/items":{"get":{"operationId":"listItems","security":[{"machine":["read"]}],
                    "responses":{"200":{"description":"ok"}}}}}
                }
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("machine")
                .put("auth_type", "oauth_client_credentials")
                .putObject("auth_config")
                .put("client_id", "service-client")
                .put("client_secret", "service-secret");

        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var tool = service.generate(document, options).tools().getFirst();

        assertThat(tool.enabled()).isTrue();
        assertThat(tool.authConfig().path("token_url").asText()).isEqualTo("https://api.example.com/oauth/token");
        assertThat(tool.authConfig().path("scopes").get(0).asText()).isEqualTo("read");
        assertThat(tool.authConfig().path("client_id").asText()).isEqualTo("service-client");
        assertThat(tool.authConfig().path("client_secret").asText()).isEqualTo("service-secret");
    }

    @Test
    void crossOriginOAuthTokenUrlRequiresExplicitOperatorTrust() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "openapi":"3.1.0","info":{"title":"machine-api","version":"1"},
                  "servers":[{"url":"https://api.example.com/"}],
                  "components":{"securitySchemes":{"machine":{"type":"oauth2","flows":{"clientCredentials":{
                    "tokenUrl":"https://auth.example.com/oauth/token","scopes":{"read":"Read access"}
                  }}}}},
                  "paths":{"/items":{"get":{"operationId":"listItems","security":[{"machine":["read"]}],
                    "responses":{"200":{"description":"ok"}}}}}
                }
                """);
        ObjectNode overrides = JSON.createObjectNode();
        ObjectNode auth = overrides
                .putObject("machine")
                .put("auth_type", "oauth_client_credentials")
                .putObject("auth_config");
        auth.put("client_id", "service-client").put("client_secret", "service-secret");

        var untrustedOptions = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var untrusted = service.generate(document, untrustedOptions);

        assertThat(untrusted.tools().getFirst().enabled()).isFalse();
        assertThat(untrusted
                        .tools()
                        .getFirst()
                        .authConfig()
                        .path("_clever_token_url_requires_trust")
                        .asBoolean())
                .isTrue();
        assertThat(untrusted.warnings())
                .anyMatch(v -> v.contains("cross-origin tokenUrl") && v.contains("trust_token_url"));

        auth.put("trust_token_url", true);
        var trustedOptions = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var trusted = service.generate(document, trustedOptions).tools().getFirst();
        assertThat(trusted.enabled()).isTrue();
        assertThat(trusted.authConfig().path("_clever_token_url_requires_trust").asBoolean(false))
                .isFalse();
    }

    @Test
    void swagger2ApplicationOAuthMapsToClientCredentials() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "swagger":"2.0","info":{"title":"legacy-machine-api","version":"1"},
                  "host":"api.example.com","basePath":"/v1","schemes":["https"],
                  "securityDefinitions":{"machine":{
                    "type":"oauth2","flow":"application","tokenUrl":"https://api.example.com/oauth/token",
                    "scopes":{"read":"Read access"}
                  }},
                  "security":[{"machine":["read"]}],
                  "paths":{"/items":{"get":{"operationId":"listItems","responses":{"200":{"description":"ok"}}}}}
                }
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("machine")
                .put("auth_type", "oauth_client_credentials")
                .putObject("auth_config")
                .put("client_id", "service-client")
                .put("client_secret", "service-secret");

        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var tool = service.generate(document, options).tools().getFirst();

        assertThat(tool.authType()).isEqualTo("oauth_client_credentials");
        assertThat(tool.authConfig().path("token_url").asText()).isEqualTo("https://api.example.com/oauth/token");
        assertThat(tool.authConfig().path("scopes").get(0).asText()).isEqualTo("read");
        assertThat(tool.enabled()).isTrue();
    }

    @Test
    void specDerivedNonHttpsOAuthTokenUrlRequiresExplicitTrust() throws Exception {
        JsonNode document = JSON.readTree(
                """
                {
                  "openapi":"3.1.0","info":{"title":"dev-api","version":"1"},
                  "servers":[{"url":"http://api.example.com/"}],
                  "components":{"securitySchemes":{"machine":{"type":"oauth2","flows":{"clientCredentials":{
                    "tokenUrl":"http://api.example.com/oauth/token","scopes":{}
                  }}}}},
                  "paths":{"/items":{"get":{"operationId":"listItems","security":[{"machine":[]}],
                    "responses":{"200":{"description":"ok"}}}}}
                }
                """);
        ObjectNode overrides = JSON.createObjectNode();
        overrides
                .putObject("machine")
                .put("auth_type", "oauth_client_credentials")
                .putObject("auth_config")
                .put("client_id", "service-client")
                .put("client_secret", "service-secret");

        var options = new OpenApiToolImportService.Options(null, "", false, overrides, null, null, true);
        var result = service.generate(document, options);

        assertThat(result.tools().getFirst().enabled()).isFalse();
        assertThat(result.warnings()).anyMatch(v -> v.contains("non-HTTPS") && v.contains("trust_token_url"));
    }
}
