from pathlib import Path

path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java')
text = path.read_text(encoding='utf-8')
old = '''            ManagedChannel managed = builder.build();
            return new OpenChannel(managed, attachMetadata(managed, service.grpcMetadata()));
'''
new = '''            ManagedChannel managed = builder.build();
            try {
                return new OpenChannel(managed, attachMetadata(managed, service.grpcMetadata()));
            } catch (GrpcReflectionException failure) {
                managed.shutdownNow();
                throw failure;
            }
'''
if old not in text:
    raise SystemExit('gRPC channel lifecycle anchor not found')
path.write_text(text.replace(old, new, 1), encoding='utf-8')
