from pathlib import Path
path = Path('core/src/test/java/icu/funkye/clever/grpc/GrpcStreamTaskServiceTest.java')
text = path.read_text()
old = 'Principal principal = new Principal(subject, CredentialType.SESSION, Set.of("grpc.invoke"), null, false);'
new = 'Principal principal = new Principal(subject, CredentialType.SESSION, Set.of("grpc.invoke"), Set.of("team-a"), false);'
if text.count(old) != 1:
    raise SystemExit('expected exactly one principal fixture')
text = text.replace(old, new, 1)
path.write_text(text)
