package icu.funkye.clever.snapshot;

/** Optional backend capability for an isolated, read-only shadow snapshot. */
@FunctionalInterface
public interface ShadowSnapshotSource {
    Object load() throws Exception;
}
