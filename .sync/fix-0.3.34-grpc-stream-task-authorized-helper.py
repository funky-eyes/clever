from pathlib import Path
path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java')
text = path.read_text()
old = 'AuthorizedTask authorized = requireAuthorized(params, request, serverId);'
count = text.count(old)
if count != 2:
    raise SystemExit(f'expected exactly 2 helper call sites, found {count}')
text = text.replace(old, 'AuthorizedTask authorized = requireAuthorizedInternal(params, request, serverId);')
path.write_text(text)
