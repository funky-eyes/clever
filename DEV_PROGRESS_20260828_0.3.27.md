# Clever 0.3.27-dev development checkpoint

## Scope

This checkpoint turns REST/OpenAPI Tool `outputSchema` from catalog metadata into an enforced MCP runtime contract without introducing a reflection-based JSON Schema engine.

## Runtime semantics

- Validate `outputSchema` only for successful 2xx upstream REST responses.
- A successful response that violates the schema becomes an MCP Tool result with `isError=true`; invalid structured content is not returned.
- Preserve HTTP status/content type metadata and expose `_meta.outputSchemaValid=false` on schema rejection.
- Valid successful responses expose `_meta.outputSchemaValid=true`.
- Non-2xx upstream responses skip output-schema validation, preserving the original upstream error payload and `isError=true` semantics.
- `clever_rest_tool_output_schema_failures_total` records schema rejections without entity/schema labels.

## Bounded JSON Schema validator

The validator is implemented directly over Jackson's tree model and adds no reflection, classpath scanning, runtime bytecode generation, or schema-engine dependency. It supports the assertion set emitted by Clever's OpenAPI importer, including local `$ref`/`$defs`, composition, object/array/string/number assertions and nullable/OpenAPI numeric compatibility.

Security and correctness boundaries:

- schema preflight validates every reachable local child schema before examining an instance, so unsupported keywords inside `not`, `if`, `anyOf`, optional properties or `$defs` cannot become fail-open branch behavior;
- external/unresolved `$ref` values fail closed;
- unsupported assertions such as dynamic/recursive refs, pattern/dependent/unevaluated assertions and legacy `dependencies`/`additionalItems` fail closed;
- schema and instance evaluation depth/counts are bounded;
- regex pattern/input sizes are bounded; backreferences, lookarounds and high-risk quantified groups are rejected before Java regex evaluation to limit ReDoS exposure;
- validation messages contain schema paths/keywords, not the rejected output value.

## Native Image contract

The implementation is intentionally reflection-free. `check-native-image-metadata.sh` and the deterministic dynamic-feature inventory still pass with exactly the existing six reviewed dynamic call sites. No reachability metadata was added for this feature.

## Verification boundary

Passed in the current environment:

- JDK 21 compile-level check for `JsonSchemaOutputValidator` and its test source using temporary type stubs;
- JDK 21 direct compile of `PlatformRuntimeMetrics`;
- Native Image metadata gate;
- Native dynamic-feature inventory gate (6 entries);
- reachability JSON parse;
- all Maven POM XML parses;
- `git diff --check`.

Full Maven/JUnit and native executable builds remain release verification steps in this runtime because Maven, GraalVM and dependency artifacts are not currently available here.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
