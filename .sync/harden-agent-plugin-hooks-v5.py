#!/usr/bin/env python3
from pathlib import Path
p=Path.cwd()/'core/src/test/java/icu/funkye/clever/a2a/RegistryA2APluginE2ETest.java'
s=p.read_text()
old='''                    List.of(), "none", null, List.of("x-keep","x-drop","authorization","cookie","x-vault-tokens"), 2_000L,
'''
new='''                    List.of("x-keep","x-drop","authorization","cookie","x-vault-tokens"), "none", null, List.of(), 2_000L,
'''
if old not in s: raise SystemExit('A2A passthrough fixture anchor missing')
p.write_text(s.replace(old,new,1))
print('fixed A2A E2E passthroughHeaders field placement')
