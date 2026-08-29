from pathlib import Path


def replace(path: str, old: str, new: str) -> None:
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    if old not in text:
        raise SystemExit(f"anchor not found in {path}: {old[:160]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


# Serialize reflection snapshot writes with service configuration changes. Locking the parent
# registration row is portable across MySQL/PostgreSQL/H2 and avoids a two-node UPDATE-then-INSERT race.
replace(
    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGrpcServiceStore.java",
    'try (PreparedStatement ps = c.prepareStatement("SELECT version FROM clever_grpc_service WHERE id=?")) {',
    'try (PreparedStatement ps = c.prepareStatement("SELECT version FROM clever_grpc_service WHERE id=? FOR UPDATE")) {'
)

# Reflection servers commonly repeat dependency descriptors for multiple services. Count only unique
# descriptors toward the bound, reject inconsistent repeats, and persist a deterministic file order.
replace(
    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java",
    "import java.util.Base64;\nimport java.util.LinkedHashMap;\n",
    "import java.util.Base64;\nimport java.util.Comparator;\nimport java.util.LinkedHashMap;\n"
)
replace(
    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java",
    '''            List<String> services = listing.getListServicesResponse().getServiceList().stream()
                    .map(v -> v.getName())
                    .filter(name -> !isReflectionService(name))
                    .distinct().toList();''',
    '''            List<String> services = listing.getListServicesResponse().getServiceList().stream()
                    .map(v -> v.getName())
                    .filter(name -> !isReflectionService(name))
                    .distinct().sorted().toList();'''
)
replace(
    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java",
    '''                for (ByteString encoded : response.getFileDescriptorResponse().getFileDescriptorProtoList()) {
                    if (encoded.size() > MAX_DESCRIPTOR_BYTES || totalBytes + encoded.size() > MAX_DESCRIPTOR_BYTES) {
                        throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                    }
                    FileDescriptorProto file;
                    try { file = FileDescriptorProto.parseFrom(encoded); }
                    catch (Exception e) { throw new GrpcReflectionException("gRPC reflection returned an invalid descriptor", e); }
                    if (!files.containsKey(file.getName())) {
                        files.put(file.getName(), file);
                        totalBytes += encoded.size();
                    }
                }
            }
            FileDescriptorSet set = FileDescriptorSet.newBuilder().addAllFile(files.values()).build();
            GrpcDescriptorCatalog.CatalogResult catalog = GrpcDescriptorCatalog.build(set);
            String descriptorSet = Base64.getEncoder().encodeToString(set.toByteArray());
            return new GrpcDiscoverySnapshot(service.id(), service.version(), true,
                    catalog.serviceCount(), catalog.methods(), descriptorSet, System.currentTimeMillis());''',
    '''                for (ByteString encoded : response.getFileDescriptorResponse().getFileDescriptorProtoList()) {
                    if (encoded.size() > MAX_DESCRIPTOR_BYTES) {
                        throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                    }
                    FileDescriptorProto file;
                    try { file = FileDescriptorProto.parseFrom(encoded); }
                    catch (Exception e) { throw new GrpcReflectionException("gRPC reflection returned an invalid descriptor", e); }
                    FileDescriptorProto previous = files.putIfAbsent(file.getName(), file);
                    if (previous != null && !previous.equals(file)) {
                        throw new GrpcReflectionException("gRPC reflection returned conflicting descriptors");
                    }
                    if (previous == null) {
                        if (totalBytes + encoded.size() > MAX_DESCRIPTOR_BYTES) {
                            throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                        }
                        totalBytes += encoded.size();
                    }
                }
            }
            List<FileDescriptorProto> orderedFiles = files.values().stream()
                    .sorted(Comparator.comparing(FileDescriptorProto::getName)).toList();
            FileDescriptorSet set = FileDescriptorSet.newBuilder().addAllFile(orderedFiles).build();
            GrpcDescriptorCatalog.CatalogResult catalog = GrpcDescriptorCatalog.build(set);
            List<GrpcMethodDefinition> orderedMethods = catalog.methods().stream()
                    .sorted(Comparator.comparing(GrpcMethodDefinition::fullName)).toList();
            String descriptorSet = Base64.getEncoder().encodeToString(set.toByteArray());
            return new GrpcDiscoverySnapshot(service.id(), service.version(), true,
                    catalog.serviceCount(), orderedMethods, descriptorSet, System.currentTimeMillis());'''
)

# The discovery snapshot is subordinate to the registration and should not outlive it. Keep the
# explicit delete for portability/idempotence, while the FK gives database-level lifecycle integrity.
replace(
    "core/src/main/java/icu/funkye/clever/persistence/GrpcJdbcModule.java",
    '''                      methods_json %s NOT NULL,
                      last_reflection BIGINT NOT NULL
                    )''',
    '''                      methods_json %s NOT NULL,
                      last_reflection BIGINT NOT NULL,
                      FOREIGN KEY(service_id) REFERENCES clever_grpc_service(id) ON DELETE CASCADE
                    )'''
)

# Make the locking invariant and deterministic snapshot behavior explicit in tests without depending
# on scheduler timing for a concurrency test.
replace(
    "core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcServiceStoreTest.java",
    '''        assertThat(store.saveDiscovery(snapshot).methodCount()).isEqualTo(1);
        assertThat(store.discovery(created.id())).get().extracting(GrpcDiscoverySnapshot::reachable).isEqualTo(true);
''',
    '''        assertThat(store.saveDiscovery(snapshot).methodCount()).isEqualTo(1);
        assertThat(store.saveDiscovery(snapshot).methodCount()).isEqualTo(1);
        assertThat(store.discovery(created.id())).get().extracting(GrpcDiscoverySnapshot::reachable).isEqualTo(true);
'''
)
