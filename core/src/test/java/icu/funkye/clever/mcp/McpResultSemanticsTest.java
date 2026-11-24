package icu.funkye.clever.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpResultSemanticsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void acceptsInputRequiredOnlyForMrtrMethods() throws Exception {
        for (String method : List.of("tools/call", "prompts/get", "resources/read")) {
            ObjectNode result = stateOnly("opaque-state");
            McpResultSemantics.validateInputRequiredResult(method, result);
            assertThat(McpResultSemantics.isInputRequired(result)).isTrue();
            assertThat(McpResultSemantics.supportsInputRequired(method)).isTrue();
        }
        assertThat(McpResultSemantics.supportsInputRequired("tools/list")).isFalse();
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/list", stateOnly("state")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("not valid for tools/list");
    }

    @Test
    void inputRequiredResourceReadDoesNotRequireCompleteCacheHints() throws Exception {
        ObjectNode result = stateOnly("opaque-state");

        McpResultSemantics.validateCacheableResult("resources/read", result);
        McpResultSemantics.validateInputRequiredResult("resources/read", result);
    }

    @Test
    void embeddedSchemaTypesRejectArraysAndObjectsAsProtocolErrors() {
        ObjectNode sampling = inputRequiredOnly();
        ObjectNode params = putValidSampling(sampling.putObject("inputRequests"), "sample");
        params.putArray("tools")
                .addObject()
                .put("name", "tool")
                .putObject("inputSchema")
                .putArray("type");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", sampling))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("inputSchema");

        ObjectNode elicitation = inputRequiredOnly();
        ObjectNode form = elicitation
                .putObject("inputRequests")
                .putObject("form")
                .put("method", "elicitation/create")
                .putObject("params");
        form.put("message", "enter value");
        ObjectNode schema = form.putObject("requestedSchema");
        schema.putObject("type");
        schema.putObject("properties");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", elicitation))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("requestedSchema");
    }

    @Test
    void containerResultTypesDoNotEscapeAsJacksonExceptions() throws Exception {
        for (var invalid : List.of(JSON.createObjectNode(), JSON.createArrayNode())) {
            ObjectNode result = JSON.createObjectNode();
            result.set("resultType", invalid);
            assertThat(McpResultSemantics.isInputRequired(result)).isFalse();
            McpResultSemantics.validateCacheableResult("tools/list", result);
            McpResultSemantics.validateCompleteResultShape("tools/list", result);
            assertThatThrownBy(() -> McpResultSemantics.validateTaskState(result, true))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                    .hasMessageContaining("resultType");
        }
    }

    @Test
    void validatesTasksExtensionResultsBeforeSuccessSettlement() throws Exception {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", "complete");
        task.put("taskId", "task-1");
        task.put("status", "working");
        task.put("createdAt", "2026-09-20T00:00:00Z");
        task.put("lastUpdatedAt", "2026-09-20T00:00:01Z");
        task.put("ttlMs", 60_000);
        task.put("pollIntervalMs", 1_000);

        McpResultSemantics.validateMethodResultShape("tasks/get", task);

        ObjectNode missingTimestamp = task.deepCopy();
        missingTimestamp.remove("lastUpdatedAt");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tasks/get", missingTimestamp))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("lastUpdatedAt");

        ObjectNode malformedAck = JSON.createObjectNode().put("resultType", "complete");
        malformedAck.put("taskId", "must-not-be-present");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tasks/update", malformedAck))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("acknowledgement");

        ObjectNode validAck = JSON.createObjectNode().put("resultType", "complete");
        validAck.putObject("_meta").put("com.example/trace", "ok");
        McpResultSemantics.validateResultMeta(validAck);
        McpResultSemantics.validateMethodResultShape("tasks/cancel", validAck);
    }

    @Test
    void validatesCreateTaskResultOnToolsCall() throws Exception {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", "task");
        task.put("taskId", "task-1");
        task.put("status", "working");
        task.put("createdAt", "2026-09-20T00:00:00Z");
        task.put("lastUpdatedAt", "2026-09-20T00:00:01Z");
        task.putNull("ttlMs");

        McpResultSemantics.validateMethodResultShape("tools/call", task);

        ObjectNode invalid = task.deepCopy();
        invalid.putNull("pollIntervalMs");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/call", invalid))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("pollIntervalMs");
    }

    @Test
    void createTaskResultUsesBaseTaskShapeWhileTasksGetRequiresDetailedPayload() throws Exception {
        for (String status : List.of("input_required", "completed", "failed")) {
            ObjectNode create = JSON.createObjectNode();
            create.put("resultType", "task");
            create.put("taskId", "task-" + status);
            create.put("status", status);
            create.put("createdAt", "2026-09-20T00:00:00Z");
            create.put("lastUpdatedAt", "2026-09-20T00:00:01Z");
            create.putNull("ttlMs");

            McpResultSemantics.validateMethodResultShape("tools/call", create);

            ObjectNode detailed = create.deepCopy();
            detailed.put("resultType", "complete");
            assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tasks/get", detailed))
                    .isInstanceOf(McpServiceException.class);
        }
    }

    @Test
    void taskResultRequiresPerRequestTasksCapability() throws Exception {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", "task");
        task.put("taskId", "task-1");
        task.put("status", "working");
        task.put("createdAt", "2026-09-20T00:00:00Z");
        task.put("lastUpdatedAt", "2026-09-20T00:00:01Z");
        task.put("ttlMs", 60_000);

        ObjectNode params = JSON.createObjectNode();
        ObjectNode capabilities = params.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities");

        assertThatThrownBy(() -> McpResultSemantics.requireResultCapabilities("tools/call", params, task))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> {
                    McpServiceException protocol = (McpServiceException) error;
                    assertThat(protocol.code()).isEqualTo(-32021);
                    assertThat(protocol.data()
                                    .path("requiredCapabilities")
                                    .path("extensions")
                                    .path("io.modelcontextprotocol/tasks")
                                    .isObject())
                            .isTrue();
                });

        ObjectNode taskCapability = capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        McpResultSemantics.requireResultCapabilities("tools/call", params, task);

        taskCapability.put("unsupported", true);
        assertThatThrownBy(() -> McpResultSemantics.requireResultCapabilities("tools/call", params, task))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32021));
    }

    @Test
    void validatesCoreContentBlockAndResourceUnionShapes() throws Exception {
        ObjectNode resourceRead = JSON.createObjectNode().put("resultType", "complete");
        resourceRead
                .putArray("contents")
                .addObject()
                .put("uri", "demo://resource")
                .put("text", "hello")
                .put("blob", "aGVsbG8=");
        McpResultSemantics.validateMethodResultShape("resources/read", resourceRead);

        ObjectNode relativeResource = JSON.createObjectNode().put("resultType", "complete");
        relativeResource
                .putArray("contents")
                .addObject()
                .put("uri", "relative/path")
                .put("text", "bad");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("resources/read", relativeResource))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("absolute URI");

        ObjectNode tool = JSON.createObjectNode().put("resultType", "complete");
        tool.putArray("content").addObject().put("type", "text").put("text", "ok");
        tool.put("isError", false);
        McpResultSemantics.validateMethodResultShape("tools/call", tool);

        ObjectNode badImage = JSON.createObjectNode().put("resultType", "complete");
        badImage.putArray("content").addObject().put("type", "image").put("data", "AQID");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/call", badImage))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("mimeType");

        ObjectNode resourceLink = JSON.createObjectNode().put("resultType", "complete");
        resourceLink
                .putArray("content")
                .addObject()
                .put("type", "resource_link")
                .put("uri", "demo://linked")
                .put("name", "linked")
                .put("size", -1);
        McpResultSemantics.validateMethodResultShape("tools/call", resourceLink);

        ObjectNode fractionalLinkSize = resourceLink.deepCopy();
        ((ObjectNode) fractionalLinkSize.path("content").get(0)).put("size", 0.5);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/call", fractionalLinkSize))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("size must be an integer");

        ObjectNode unknownContent = JSON.createObjectNode().put("resultType", "complete");
        unknownContent.putArray("content").addObject().put("type", "future-unknown");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/call", unknownContent))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("unsupported type");

        ObjectNode prompt = JSON.createObjectNode().put("resultType", "complete");
        prompt.put("description", "Prompt description");
        ObjectNode message = prompt.putArray("messages").addObject();
        message.put("role", "assistant");
        message.putObject("content").put("type", "text").put("text", "hello");
        McpResultSemantics.validateMethodResultShape("prompts/get", prompt);

        ObjectNode badDescription = prompt.deepCopy();
        badDescription.put("description", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("prompts/get", badDescription))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("description");

        message.put("role", "system");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("prompts/get", prompt))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("role");
    }

    @Test
    void validatesKnownServerCapabilitiesWhilePreservingOpenCapabilitySet() throws Exception {
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        result.putArray("supportedVersions").add("2026-07-28");
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools").put("listChanged", true);
        capabilities.putObject("resources").put("subscribe", false).put("listChanged", true);
        capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        capabilities.putObject("experimental").putObject("vendor-feature");
        capabilities.putObject("vendorUnknown").put("anything", true);
        result.put("instructions", "Use carefully");

        McpResultSemantics.validateMethodResultShape("server/discover", result);

        ObjectNode badBoolean = result.deepCopy();
        ((ObjectNode) badBoolean.path("capabilities").path("tools")).put("listChanged", "yes");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("server/discover", badBoolean))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("listChanged");

        ObjectNode badExtension = result.deepCopy();
        ((ObjectNode) badExtension.path("capabilities").path("extensions"))
                .removeAll()
                .putObject("tasks");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("server/discover", badExtension))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("extension identifier");

        ObjectNode badTaskSettings = result.deepCopy();
        ((ObjectNode) badTaskSettings.path("capabilities").path("extensions").path("io.modelcontextprotocol/tasks"))
                .put("unsupported", true);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("server/discover", badTaskSettings))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("io.modelcontextprotocol/tasks")
                .hasMessageContaining("empty object");

        ObjectNode badInstructions = result.deepCopy();
        badInstructions.put("instructions", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("server/discover", badInstructions))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("instructions");
    }

    @Test
    void validatesAnnotationsIconsAndToolAnnotationTypesWithoutEnforcingShouldText() throws Exception {
        ObjectNode tools = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode tool = tools.putArray("tools").addObject();
        tool.put("name", "icon-tool");
        tool.putObject("inputSchema").put("type", "object");
        tool.putObject("annotations")
                .put("title", "Icon Tool")
                .put("readOnlyHint", true)
                .put("destructiveHint", false)
                .put("idempotentHint", true)
                .put("openWorldHint", false);
        ObjectNode icon = tool.putArray("icons").addObject();
        icon.put("src", "data:image/png;base64,AQID");
        icon.putArray("sizes").add("not-WxH-but-only-SHOULD");
        icon.put("theme", "dark");
        McpResultSemantics.validateMethodResultShape("tools/list", tools);

        ObjectNode missingRootType = tools.deepCopy();
        ((ObjectNode) missingRootType.path("tools").get(0).path("inputSchema")).remove("type");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/list", missingRootType))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("type=object");

        ObjectNode badToolHint = tools.deepCopy();
        ((ObjectNode) badToolHint.path("tools").get(0).path("annotations")).put("readOnlyHint", "yes");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/list", badToolHint))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("readOnlyHint");

        ObjectNode badTheme = tools.deepCopy();
        ((ObjectNode) badTheme.path("tools").get(0).path("icons").get(0)).put("theme", "auto");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/list", badTheme))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("theme");

        ObjectNode resources = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode resource = resources
                .putArray("resources")
                .addObject()
                .put("uri", "demo://resource")
                .put("name", "resource");
        ObjectNode annotations = resource.putObject("annotations");
        annotations.putArray("audience").add("user").add("assistant");
        annotations.put("priority", 0.5);
        annotations.put("lastModified", "not-a-timestamp-but-only-SHOULD-be-ISO");
        McpResultSemantics.validateMethodResultShape("resources/list", resources);

        ObjectNode badPriority = resources.deepCopy();
        ((ObjectNode) badPriority.path("resources").get(0).path("annotations")).put("priority", 1.1);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("resources/list", badPriority))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("priority");

        ObjectNode badAudience = resources.deepCopy();
        ((ObjectNode) badAudience.path("resources").get(0).path("annotations"))
                .putArray("audience")
                .add("system");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("resources/list", badAudience))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("audience");
    }

    @Test
    void resultServerInfoMustMatchImplementationShapeWhenPresent() throws Exception {
        ObjectNode valid = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode serverInfo = valid.putObject("_meta").putObject("io.modelcontextprotocol/serverInfo");
        serverInfo.put("name", "server");
        serverInfo.put("title", "Display Server");
        serverInfo.put("version", "1.0");
        serverInfo.put("description", "Test implementation");
        serverInfo.put("websiteUrl", "https://example.test/");
        serverInfo
                .putArray("icons")
                .addObject()
                .put("src", "https://example.test/icon.png")
                .put("mimeType", "image/png")
                .put("theme", "light");
        McpResultSemantics.validateResultMeta(valid);

        ObjectNode scalar = JSON.createObjectNode().put("resultType", "complete");
        scalar.putObject("_meta").put("io.modelcontextprotocol/serverInfo", "spoofed");
        assertThatThrownBy(() -> McpResultSemantics.validateResultMeta(scalar))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("serverInfo");

        ObjectNode missingVersion = JSON.createObjectNode().put("resultType", "complete");
        missingVersion
                .putObject("_meta")
                .putObject("io.modelcontextprotocol/serverInfo")
                .put("name", "server");
        assertThatThrownBy(() -> McpResultSemantics.validateResultMeta(missingVersion))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("version must be a string");

        ObjectNode badWebsite = valid.deepCopy();
        ((ObjectNode) badWebsite.path("_meta").path("io.modelcontextprotocol/serverInfo"))
                .put("websiteUrl", "relative/site");
        assertThatThrownBy(() -> McpResultSemantics.validateResultMeta(badWebsite))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("absolute URI");
    }

    @Test
    void validatesListDescriptorRequiredFieldsWithoutOverEnforcingShouldRules() throws Exception {
        ObjectNode tools = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode tool = tools.putArray("tools").addObject();
        tool.put("name", "name with spaces remains schema-valid");
        tool.putObject("inputSchema").put("type", "object");
        McpResultSemantics.validateMethodResultShape("tools/list", tools);

        ObjectNode badTool = JSON.createObjectNode().put("resultType", "complete");
        badTool.putArray("tools").addObject().put("name", "missing-schema");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/list", badTool))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("inputSchema");

        ObjectNode badOutputDialect = tools.deepCopy();
        ((ObjectNode) badOutputDialect.path("tools").get(0))
                .putObject("outputSchema")
                .put("$schema", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("tools/list", badOutputDialect))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("outputSchema")
                .hasMessageContaining("$schema");

        ObjectNode resources = JSON.createObjectNode().put("resultType", "complete");
        resources
                .putArray("resources")
                .addObject()
                .put("uri", "demo://resource")
                .put("name", "resource")
                .put("size", -1);
        // The wire schema requires an integer but does not impose a minimum.
        McpResultSemantics.validateMethodResultShape("resources/list", resources);

        ObjectNode fractionalResourceSize = resources.deepCopy();
        ((ObjectNode) fractionalResourceSize.path("resources").get(0)).put("size", 0.5);
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("resources/list", fractionalResourceSize))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("size must be an integer");

        ObjectNode missingResourceName = JSON.createObjectNode().put("resultType", "complete");
        missingResourceName.putArray("resources").addObject().put("uri", "demo://resource");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("resources/list", missingResourceName))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("name");

        ObjectNode templates = JSON.createObjectNode().put("resultType", "complete");
        templates
                .putArray("resourceTemplates")
                .addObject()
                .put("uriTemplate", "demo://resource/{id}")
                .put("name", "template");
        McpResultSemantics.validateMethodResultShape("resources/templates/list", templates);

        ObjectNode prompts = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode prompt = prompts.putArray("prompts").addObject().put("name", "prompt");
        prompt.putArray("arguments")
                .addObject()
                .put("name", "city")
                .put("description", "City")
                .put("required", true);
        McpResultSemantics.validateMethodResultShape("prompts/list", prompts);

        prompt.withArray("arguments").addObject().put("name", "bad").put("required", "yes");
        assertThatThrownBy(() -> McpResultSemantics.validateMethodResultShape("prompts/list", prompts))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("required");
    }

    @Test
    void acceptsEmbeddedInputRequestsAndOpaqueStateWithoutInterpretingState() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        putValidFormElicitation(requests, "confirm");
        putValidSampling(requests, "sample");
        requests.putObject("roots").put("method", "roots/list");
        result.put("requestState", "  opaque\u0000state  ");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);
        assertThat(result.path("requestState").asText()).isEqualTo("  opaque\u0000state  ");
    }

    @Test
    void presenceRuleAllowsEmptyInputRequestMap() throws Exception {
        ObjectNode result = inputRequiredOnly();
        result.putObject("inputRequests");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);
    }

    @Test
    void missingEmbeddedCapabilitiesAreReportedAsRequiredCapabilities() {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        putValidFormElicitation(requests, "confirm");
        ObjectNode sampleParams = putValidSampling(requests, "sample");
        sampleParams.putArray("tools");
        requests.putObject("roots").put("method", "roots/list");

        ObjectNode params = JSON.createObjectNode();
        params.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities");

        assertThatThrownBy(() -> McpResultSemantics.requireInputRequestCapabilities("tools/call", params, result))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> {
                    McpServiceException protocol = (McpServiceException) error;
                    assertThat(protocol.code()).isEqualTo(-32021);
                    assertThat(protocol.data()
                                    .path("requiredCapabilities")
                                    .path("elicitation")
                                    .path("form")
                                    .isObject())
                            .isTrue();
                    assertThat(protocol.data()
                                    .path("requiredCapabilities")
                                    .path("sampling")
                                    .path("tools")
                                    .isObject())
                            .isTrue();
                    assertThat(protocol.data()
                                    .path("requiredCapabilities")
                                    .path("roots")
                                    .isObject())
                            .isTrue();
                });
    }

    @Test
    void declaredEmbeddedCapabilitiesAllowInputRequiredResult() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        putValidFormElicitation(requests, "confirm");
        ObjectNode sampleParams = putValidSampling(requests, "sample");
        sampleParams.putArray("tools");
        requests.putObject("roots").put("method", "roots/list");

        ObjectNode params = JSON.createObjectNode();
        ObjectNode capabilities = params.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities");
        capabilities.putObject("elicitation");
        capabilities.putObject("sampling").putObject("tools");
        capabilities.putObject("roots");

        McpResultSemantics.requireInputRequestCapabilities("tools/call", params, result);
    }

    @Test
    void taskInputRequestsUseTheSameCapabilityGate() {
        ObjectNode task = JSON.createObjectNode().put("resultType", "complete").put("status", "input_required");
        task.putObject("inputRequests")
                .putObject("roots")
                .put("method", "roots/list")
                .putObject("params");
        ObjectNode params = JSON.createObjectNode();
        params.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities");

        assertThatThrownBy(() -> McpResultSemantics.requireInputRequestCapabilities("tasks/get", params, task))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> {
                    McpServiceException protocol = (McpServiceException) error;
                    assertThat(protocol.code()).isEqualTo(-32021);
                    assertThat(protocol.data()
                                    .path("requiredCapabilities")
                                    .path("roots")
                                    .isObject())
                            .isTrue();
                });
    }

    @Test
    void validatesEmbeddedRequestMethodSpecificEnvelopes() {
        ObjectNode missingSamplingParams = inputRequiredOnly();
        missingSamplingParams.putObject("inputRequests").putObject("sample").put("method", "sampling/createMessage");

        ObjectNode missingSamplingFields = inputRequiredOnly();
        missingSamplingFields
                .putObject("inputRequests")
                .putObject("sample")
                .put("method", "sampling/createMessage")
                .putObject("params")
                .putArray("messages");

        ObjectNode malformedForm = inputRequiredOnly();
        ObjectNode formParams = malformedForm
                .putObject("inputRequests")
                .putObject("confirm")
                .put("method", "elicitation/create")
                .putObject("params");
        formParams.put("message", "continue?");
        formParams.putObject("requestedSchema").put("type", "object");

        ObjectNode malformedUrl = inputRequiredOnly();
        ObjectNode urlParams = malformedUrl
                .putObject("inputRequests")
                .putObject("login")
                .put("method", "elicitation/create")
                .putObject("params");
        urlParams.put("message", "sign in");
        urlParams.put("mode", "url");
        urlParams.put("url", 42);

        for (ObjectNode result : List.of(missingSamplingParams, missingSamplingFields, malformedForm, malformedUrl)) {
            assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", result))
                    .as(result.toString())
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid input_required");
        }
    }

    @Test
    void embeddedRootsMetadataUsesSharedMetaGrammar() throws Exception {
        ObjectNode valid = inputRequiredOnly();
        valid.putObject("inputRequests")
                .putObject("roots")
                .put("method", "roots/list")
                .putObject("params")
                .putObject("_meta")
                .put("com.example/trace", "ok");
        McpResultSemantics.validateInputRequiredResult("tools/call", valid);

        ObjectNode invalid = valid.deepCopy();
        ((ObjectNode) invalid.path("inputRequests").path("roots").path("params").path("_meta")).put("bad//key", true);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", invalid))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("roots/list params._meta");
    }

    @Test
    void acceptsValidUrlElicitationAndSamplingOptions() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");

        ObjectNode urlParams =
                requests.putObject("login").put("method", "elicitation/create").putObject("params");
        urlParams.put("message", "sign in");
        urlParams.put("mode", "url");
        urlParams.put("url", "https://example.com/login");

        ObjectNode sampleParams = putValidSampling(requests, "sample");
        sampleParams.put("includeContext", "none");
        sampleParams.putArray("stopSequences").add("STOP");
        sampleParams.putObject("metadata").put("trace", "abc");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);
    }

    @Test
    void samplingEmbeddedRequestUsesReleasedUnionShapesAndNumericSemantics() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        ObjectNode params = requests.putObject("sample")
                .put("method", "sampling/createMessage")
                .putObject("params");
        params.put("maxTokens", 64);
        params.put("temperature", 0.25);
        params.put("includeContext", "none");
        params.putArray("stopSequences").add("STOP");

        ObjectNode user = params.putArray("messages").addObject();
        user.put("role", "user");
        user.putObject("content").put("type", "text").put("text", "hello");

        ObjectNode assistant = (ObjectNode) params.withArray("messages").addObject();
        assistant.put("role", "assistant");
        ObjectNode toolUse = assistant.putArray("content").addObject();
        toolUse.put("type", "tool_use");
        toolUse.put("id", "call-1");
        toolUse.put("name", "lookup");
        toolUse.putObject("input").put("q", "weather");
        ObjectNode toolResult = assistant.withArray("content").addObject();
        toolResult.put("type", "tool_result");
        toolResult.put("toolUseId", "call-1");
        toolResult.putArray("content").addObject().put("type", "text").put("text", "sunny");
        toolResult.put("structuredContent", 42);
        toolResult.put("isError", false);

        ObjectNode preferences = params.putObject("modelPreferences");
        preferences.putArray("hints").addObject().put("name", "fast");
        preferences.put("costPriority", 0.1);
        preferences.put("speedPriority", 1.0);
        preferences.put("intelligencePriority", 0.75);
        params.putObject("toolChoice").put("mode", "required");

        ObjectNode tool = params.putArray("tools").addObject();
        tool.put("name", "lookup");
        tool.putObject("inputSchema").put("type", "object");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);

        ObjectNode fractionalMaxTokens = result.deepCopy();
        ((ObjectNode) fractionalMaxTokens.path("inputRequests").path("sample").path("params")).put("maxTokens", 64.5);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", fractionalMaxTokens))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("maxTokens")
                .hasMessageContaining("integer");

        ObjectNode badRole = result.deepCopy();
        ((ObjectNode) badRole.path("inputRequests")
                        .path("sample")
                        .path("params")
                        .path("messages")
                        .get(0))
                .put("role", "system");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", badRole))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("message role");

        ObjectNode badToolChoice = result.deepCopy();
        ((ObjectNode) badToolChoice
                        .path("inputRequests")
                        .path("sample")
                        .path("params")
                        .path("toolChoice"))
                .put("mode", "sometimes");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", badToolChoice))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("toolChoice.mode");

        ObjectNode badSamplingToolTitle = result.deepCopy();
        ((ObjectNode) badSamplingToolTitle
                        .path("inputRequests")
                        .path("sample")
                        .path("params")
                        .path("tools")
                        .get(0))
                .put("title", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", badSamplingToolTitle))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("title");

        ObjectNode badSamplingOutputDialect = result.deepCopy();
        ((ObjectNode) badSamplingOutputDialect
                        .path("inputRequests")
                        .path("sample")
                        .path("params")
                        .path("tools")
                        .get(0))
                .putObject("outputSchema")
                .put("$schema", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", badSamplingOutputDialect))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("outputSchema")
                .hasMessageContaining("$schema");

        ObjectNode badPriority = result.deepCopy();
        ((ObjectNode) badPriority
                        .path("inputRequests")
                        .path("sample")
                        .path("params")
                        .path("modelPreferences"))
                .put("speedPriority", 1.1);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", badPriority))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("speedPriority");
    }

    @Test
    void elicitationEmbeddedRequestValidatesRestrictedPrimitiveSchemas() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        ObjectNode params =
                requests.putObject("form").put("method", "elicitation/create").putObject("params");
        params.put("message", "Fill in details");
        ObjectNode schema = params.putObject("requestedSchema");
        schema.put("type", "object");
        schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        ObjectNode properties = schema.putObject("properties");

        properties
                .putObject("email")
                .put("type", "string")
                .put("format", "email")
                .put("minLength", 1)
                .put("default", "a@example.test");

        properties
                .putObject("count")
                .put("type", "integer")
                .put("minimum", -1.5)
                .put("maximum", 10.5)
                .put("default", 2);

        properties.putObject("enabled").put("type", "boolean").put("default", true);

        ObjectNode color = properties.putObject("color");
        color.put("type", "string");
        color.putArray("oneOf").addObject().put("const", "red").put("title", "Red");
        color.withArray("oneOf").addObject().put("const", "blue").put("title", "Blue");

        ObjectNode tags = properties.putObject("tags");
        tags.put("type", "array");
        tags.put("minItems", 0);
        tags.putObject("items").put("type", "string").putArray("enum").add("a").add("b");
        tags.putArray("default").add("a");
        schema.putArray("required").add("email");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);

        ObjectNode titledMultiWithExtensionEnum = result.deepCopy();
        ObjectNode extendedTags = (ObjectNode) titledMultiWithExtensionEnum
                .path("inputRequests")
                .path("form")
                .path("params")
                .path("requestedSchema")
                .path("properties")
                .path("tags");
        ObjectNode extendedItems = (ObjectNode) extendedTags.get("items");
        extendedItems.remove("type");
        extendedItems.remove("enum");
        extendedItems.putArray("anyOf").addObject().put("const", "a").put("title", "A");
        extendedItems.withArray("anyOf").addObject().put("const", "b").put("title", "B");
        // Schema objects are open. This extra enum field does not invalidate the titled-anyOf union branch.
        extendedItems.putArray("enum").add("extension-metadata");
        McpResultSemantics.validateInputRequiredResult("tools/call", titledMultiWithExtensionEnum);

        ObjectNode untitledMultiWithMalformedExtensionAnyOf = result.deepCopy();
        ObjectNode untitledItems = (ObjectNode) untitledMultiWithMalformedExtensionAnyOf
                .path("inputRequests")
                .path("form")
                .path("params")
                .path("requestedSchema")
                .path("properties")
                .path("tags")
                .path("items");
        untitledItems.putArray("anyOf").addObject().put("const", 1);
        McpResultSemantics.validateInputRequiredResult("tools/call", untitledMultiWithMalformedExtensionAnyOf);

        ObjectNode fractionalMinLength = result.deepCopy();
        ((ObjectNode) fractionalMinLength
                        .path("inputRequests")
                        .path("form")
                        .path("params")
                        .path("requestedSchema")
                        .path("properties")
                        .path("email"))
                .put("minLength", 1.5);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", fractionalMinLength))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("minLength")
                .hasMessageContaining("integer");

        ObjectNode fractionalMinItems = result.deepCopy();
        ((ObjectNode) fractionalMinItems
                        .path("inputRequests")
                        .path("form")
                        .path("params")
                        .path("requestedSchema")
                        .path("properties")
                        .path("tags"))
                .put("minItems", 0.5);
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", fractionalMinItems))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("minItems")
                .hasMessageContaining("integer");

        ObjectNode nestedObject = result.deepCopy();
        ((ObjectNode) nestedObject
                        .path("inputRequests")
                        .path("form")
                        .path("params")
                        .path("requestedSchema")
                        .path("properties"))
                .putObject("nested")
                .put("type", "object");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", nestedObject))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("type must be string, number, integer, boolean, or array enum");

        ObjectNode openStringSchema = result.deepCopy();
        ((ObjectNode) openStringSchema
                        .path("inputRequests")
                        .path("form")
                        .path("params")
                        .path("requestedSchema")
                        .path("properties")
                        .path("color")
                        .path("oneOf")
                        .get(0))
                .put("const", 1);
        // Ordinary StringSchema is an overlapping open branch of PrimitiveSchemaDefinition.anyOf, so malformed
        // extension-shaped oneOf metadata cannot invalidate an otherwise valid type=string schema.
        McpResultSemantics.validateInputRequiredResult("tools/call", openStringSchema);

        ObjectNode relativeUrl = inputRequiredOnly();
        ObjectNode url = relativeUrl
                .putObject("inputRequests")
                .putObject("url")
                .put("method", "elicitation/create")
                .putObject("params");
        url.put("mode", "url");
        url.put("message", "Open");
        url.put("url", "relative/path");
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", relativeUrl))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("absolute URI");
    }

    @Test
    void retryValidationPreservesOpaqueStateAndValidatesBareResponses() throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("requestState", "  opaque\u0000state  ");
        params.putObject("inputResponses").putObject("answer").put("action", "accept");

        McpResultSemantics.validateRetryParams("tools/call", params);
        assertThat(params.path("requestState").asText()).isEqualTo("  opaque\u0000state  ");
    }

    @Test
    void rejectsMalformedInputRequiredShape() {
        for (ObjectNode result : List.of(
                inputRequiredOnly(),
                numericRequestState(),
                inputRequestValue("not-a-request"),
                inputRequest("tools/call", JSON.createObjectNode()),
                inputRequest("elicitation/create", JSON.createArrayNode()))) {
            assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", result))
                    .as(result.toString())
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid input_required");
        }
    }

    @Test
    void rejectsMalformedRetryShape() {
        ObjectNode unsupported = JSON.createObjectNode().put("requestState", "state");
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/list", unsupported))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("not valid for tools/list");

        ObjectNode numericState = JSON.createObjectNode().put("requestState", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/call", numericState))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("requestState");

        ObjectNode scalarResponse = JSON.createObjectNode();
        scalarResponse.putObject("inputResponses").put("answer", "bad");
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/call", scalarResponse))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("bare response objects");
    }

    private static void putValidFormElicitation(ObjectNode requests, String key) {
        ObjectNode params =
                requests.putObject(key).put("method", "elicitation/create").putObject("params");
        params.put("message", "continue?");
        ObjectNode schema = params.putObject("requestedSchema");
        schema.put("type", "object");
        schema.putObject("properties");
    }

    private static ObjectNode putValidSampling(ObjectNode requests, String key) {
        ObjectNode params =
                requests.putObject(key).put("method", "sampling/createMessage").putObject("params");
        params.putArray("messages");
        params.put("maxTokens", 64);
        return params;
    }

    private static ObjectNode stateOnly(String state) {
        ObjectNode result = inputRequiredOnly();
        result.put("requestState", state);
        return result;
    }

    private static ObjectNode inputRequiredOnly() {
        return JSON.createObjectNode().put("resultType", "input_required");
    }

    private static ObjectNode numericRequestState() {
        ObjectNode result = inputRequiredOnly();
        result.put("requestState", 42);
        return result;
    }

    private static ObjectNode inputRequestValue(String value) {
        ObjectNode result = inputRequiredOnly();
        result.putObject("inputRequests").put("bad", value);
        return result;
    }

    private static ObjectNode inputRequest(String method, tools.jackson.databind.JsonNode params) {
        ObjectNode result = inputRequiredOnly();
        ObjectNode request = result.putObject("inputRequests").putObject("bad");
        request.put("method", method);
        request.set("params", params);
        return result;
    }
}
