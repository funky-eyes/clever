#!/usr/bin/env python3
from pathlib import Path

root=Path.cwd()
test=root/'core/src/test/java/icu/funkye/clever/localcatalog/RegistryPromptResourcePluginE2ETest.java'
t=test.read_text()
old='''        Principal alice = new Principal("alice", true, false, CredentialType.API_KEY,
                Set.of("prompts.read","resources.read"), Set.of(), Set.of(), false);
'''
new='''        Principal alice = new Principal("alice", CredentialType.API_TOKEN,
                Set.of("prompts.read","resources.read"), Set.of(), false);
'''
if old not in t: raise SystemExit('Principal fixture anchor missing')
test.write_text(t.replace(old,new,1))
print('fixed prompt/resource visibility test Principal fixture')
