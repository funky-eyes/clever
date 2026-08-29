from pathlib import Path


def replace(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected one replacement, found {count}")
    p.write_text(text.replace(old, new))


replace(
    "core/src/main/java/icu/funkye/clever/localcatalog/JsonSchemaOutputValidator.java",
    """            if (!safeRegexSubset(expression)) {
                return state.fail(path, "pattern", "pattern uses a regex construct that is not allowed by the bounded validator", recordErrors);
            }
            try {
                if (!Pattern.compile(expression).matcher(text).find()) {
                    return state.fail(path, "pattern", "string does not match pattern", recordErrors);
                }
            } catch (PatternSyntaxException invalid) {
                return state.fail(path, "pattern", "schema contains an invalid regular expression", recordErrors);
            }""",
    """            final Pattern compiled;
            try {
                compiled = Pattern.compile(expression);
            } catch (PatternSyntaxException invalid) {
                return state.fail(path, "pattern", "schema contains an invalid regular expression", recordErrors);
            }
            if (!safeRegexSubset(expression)) {
                return state.fail(path, "pattern", "pattern uses a regex construct that is not allowed by the bounded validator", recordErrors);
            }
            if (!compiled.matcher(text).find()) {
                return state.fail(path, "pattern", "string does not match pattern", recordErrors);
            }""")

replace(
    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java",
    """    static void validateDocumentComplexity(JsonNode root) {
        if (root == null) return;
        ArrayDeque<NodeDepth> stack = new ArrayDeque<>();
        IdentityHashMap<JsonNode, Boolean> seen = new IdentityHashMap<>();
        stack.push(new NodeDepth(root, 0));
        int nodes = 0;
        while (!stack.isEmpty()) {
            NodeDepth current = stack.pop();
            if (current.depth() > MAX_DOCUMENT_DEPTH) {
                throw new IllegalArgumentException("OpenAPI document exceeds maximum nesting depth " + MAX_DOCUMENT_DEPTH);
            }
            if (seen.put(current.node(), Boolean.TRUE) != null) {
                throw new IllegalArgumentException("OpenAPI document contains cyclic/shared node references");
            }
            if (++nodes > MAX_DOCUMENT_NODES) {
                throw new IllegalArgumentException("OpenAPI document exceeds maximum node count " + MAX_DOCUMENT_NODES);
            }
            var children = current.node().elements();
            while (children.hasNext()) stack.push(new NodeDepth(children.next(), current.depth() + 1));
        }
    }""",
    """    static void validateDocumentComplexity(JsonNode root) {
        if (root == null) return;
        ArrayDeque<NodeFrame> stack = new ArrayDeque<>();
        IdentityHashMap<JsonNode, Boolean> ancestors = new IdentityHashMap<>();
        stack.push(new NodeFrame(root, 0, false));
        int nodes = 0;
        while (!stack.isEmpty()) {
            NodeFrame current = stack.pop();
            JsonNode node = current.node();
            if (current.exit()) {
                if (node.isContainerNode()) ancestors.remove(node);
                continue;
            }
            if (current.depth() > MAX_DOCUMENT_DEPTH) {
                throw new IllegalArgumentException("OpenAPI document exceeds maximum nesting depth " + MAX_DOCUMENT_DEPTH);
            }
            if (++nodes > MAX_DOCUMENT_NODES) {
                throw new IllegalArgumentException("OpenAPI document exceeds maximum node count " + MAX_DOCUMENT_NODES);
            }
            if (!node.isContainerNode()) continue;
            if (ancestors.put(node, Boolean.TRUE) != null) {
                throw new IllegalArgumentException("OpenAPI document contains cyclic node references");
            }
            stack.push(new NodeFrame(node, current.depth(), true));
            var children = node.elements();
            while (children.hasNext()) stack.push(new NodeFrame(children.next(), current.depth() + 1, false));
        }
    }""")
replace(
    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java",
    "    private record NodeDepth(JsonNode node, int depth) { }",
    "    private record NodeFrame(JsonNode node, int depth, boolean exit) { }")

replace(
    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java",
    """            if (!candidate.isAbsolute()) {
                if (baseUrl == null || baseUrl.isBlank()) return null;
                candidate = URI.create(baseUrl).resolve(candidate);
            }
            if (candidate.getHost() == null""",
    """            if (!candidate.isAbsolute()) {
                if (baseUrl == null || baseUrl.isBlank()) return null;
                candidate = URI.create(baseUrl).resolve(candidate);
            }
            candidate = candidate.normalize();
            if (candidate.getHost() == null""")

test_path = Path("core/src/test/java/icu/funkye/clever/localcatalog/OpenApiToolImportServiceTest.java")
text = test_path.read_text()
anchor = """    @Test
    void rejectsUnsupportedDocumentVersion() throws Exception {"""
test = """    @Test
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

"""
if text.count(anchor) != 1:
    raise SystemExit("OpenApiToolImportServiceTest: anchor mismatch")
test_path.write_text(text.replace(anchor, test + anchor))
