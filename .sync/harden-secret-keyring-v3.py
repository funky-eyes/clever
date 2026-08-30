from pathlib import Path

files = [
    'core/src/test/java/icu/funkye/clever/persistence/JdbcLocalCatalogStoreTest.java',
    'core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcServiceStoreTest.java',
    'core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcStreamTaskStateStoreTest.java',
    'core/src/test/java/icu/funkye/clever/persistence/JdbcGatewayOAuthStoreTest.java',
]
changed = 0
for name in files:
    path = Path(name)
    text = path.read_text()
    count = text.count('startsWith("v1:")')
    if count == 0:
        raise SystemExit(f'missing legacy v1 assertion in {name}')
    text = text.replace('startsWith("v1:")', 'startsWith("v2:")')
    path.write_text(text)
    changed += count
if changed != 10:
    raise SystemExit(f'expected exactly 10 legacy envelope assertions, changed {changed}')
print('updated 10 persisted-secret assertions from legacy v1 envelope to versioned v2 envelope')
