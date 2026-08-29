from pathlib import Path

path = Path('core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java')
text = path.read_text()

old_a2a = '''        JsonNode values = root.get("a2a_agents");
        if (values == null || !values.isArray()) return Set.of();
        requireA2AStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
'''
new_a2a = '''        JsonNode values = root.get("a2a_agents");
        if (values == null || !values.isArray() || values.isEmpty()) return Set.of();
        requireA2AStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
'''
if old_a2a not in text:
    raise SystemExit('A2A resolver anchor not found')
text = text.replace(old_a2a, new_a2a, 1)

old_grpc = '''        JsonNode values = root.get("grpc_services");
        if (values == null || !values.isArray()) return Set.of();
        requireGrpcStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
'''
new_grpc = '''        JsonNode values = root.get("grpc_services");
        if (values == null || !values.isArray() || values.isEmpty()) return Set.of();
        requireGrpcStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
'''
if old_grpc not in text:
    raise SystemExit('gRPC resolver anchor not found')
text = text.replace(old_grpc, new_grpc, 1)

path.write_text(text)
