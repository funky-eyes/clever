from pathlib import Path
p = Path('core/src/test/java/icu/funkye/clever/security/SecretMaintenanceApiTest.java')
s = p.read_text()
old1 = '''        assertThat(body.path("readable_key_ids")).extracting(JsonNode::asText)\n                .containsExactly(CURRENT, OLD);\n'''
new1 = '''        JsonNode readable = body.path("readable_key_ids");\n        assertThat(readable.isArray()).isTrue();\n        assertThat(readable.size()).isEqualTo(2);\n        assertThat(readable.get(0).asText()).isEqualTo(CURRENT);\n        assertThat(readable.get(1).asText()).isEqualTo(OLD);\n'''
old2 = '''        assertThat(body.path("allowed_key_ids")).extracting(JsonNode::asText).containsExactly(CURRENT);\n'''
new2 = '''        JsonNode allowedIds = body.path("allowed_key_ids");\n        assertThat(allowedIds.isArray()).isTrue();\n        assertThat(allowedIds.size()).isEqualTo(1);\n        assertThat(allowedIds.get(0).asText()).isEqualTo(CURRENT);\n'''
if old1 not in s or old2 not in s:
    raise SystemExit('SecretMaintenanceApiTest array assertion shape changed')
s = s.replace(old1, new1, 1).replace(old2, new2, 1)
p.write_text(s)
print('hardened SecretMaintenanceApiTest array assertions')
