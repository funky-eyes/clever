#!/usr/bin/env python3
from pathlib import Path
p=Path.cwd()/'core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
s=p.read_text()
if 'import java.util.Map;' not in s:
    anchor='import java.util.List;\n'
    if anchor not in s: raise SystemExit('java.util.List import anchor missing')
    s=s.replace(anchor,anchor+'import java.util.Map;\n',1)
p.write_text(s)
print('fixed RegistryMcpGatewayService Map import')
