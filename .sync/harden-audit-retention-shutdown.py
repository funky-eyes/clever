from pathlib import Path

service_path = Path("core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java")
service = service_path.read_text()
old = '''    @Override
    public void close() {
        if (scheduler != null) scheduler.shutdownNow();
    }
'''
new = '''    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Audit retention worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for the audit retention worker to stop");
        }
    }
'''
if old not in service:
    raise SystemExit("AuditRetentionService close block not found")
service_path.write_text(service.replace(old, new, 1))

test_path = Path("core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java")
test = test_path.read_text()
test = test.replace(
    'import java.util.Optional;\n',
    'import java.util.Optional;\nimport java.util.concurrent.CountDownLatch;\nimport java.util.concurrent.TimeUnit;\n',
    1)
needle = '''    @Test
    void disabledRetentionPerformsNoStoreDeletes() throws Exception {
'''
addition = '''    @Test
    void closeInterruptsAndWaitsForAnActiveCleanup() throws Exception {
        BlockingStore store = new BlockingStore();
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofSeconds(1), 1, 1);
        AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L);
        service.start();
        try {
            assertThat(store.started.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            service.close();
        }
        assertThat(store.interrupted.await(1, TimeUnit.SECONDS)).isTrue();
    }

'''
if needle not in test:
    raise SystemExit("AuditRetentionServiceTest insertion point not found")
test = test.replace(needle, addition + needle, 1)
class_needle = '''    private static final class RecordingStore implements AuditTrailStore {
'''
blocking = '''    private static final class BlockingStore implements AuditTrailStore {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);
        private final CountDownLatch block = new CountDownLatch(1);

        @Override public void append(AuditRecord record) {}
        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }

        @Override
        public int deleteOlderThan(long cutoffExclusive, int limit) {
            started.countDown();
            try {
                block.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return 0;
        }
    }

'''
if class_needle not in test:
    raise SystemExit("AuditRetentionServiceTest class insertion point not found")
test_path.write_text(test.replace(class_needle, blocking + class_needle, 1))
