#!/usr/bin/env python3
from pathlib import Path
p=Path.cwd()/'core/src/test/java/icu/funkye/clever/a2a/RegistryA2APluginE2ETest.java'
s=p.read_text()
if 'import com.fasterxml.jackson.databind.node.ObjectNode;' not in s:
    anchor='import com.fasterxml.jackson.databind.ObjectMapper;\n'
    if anchor not in s: raise SystemExit('ObjectMapper import anchor missing')
    s=s.replace(anchor,anchor+'import com.fasterxml.jackson.databind.node.ObjectNode;\n',1)
p.write_text(s)
print('fixed RegistryA2APluginE2ETest ObjectNode import')
