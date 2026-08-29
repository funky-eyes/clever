from pathlib import Path

root = Path('.')

# Avoid Java Unicode-escape preprocessing on a literal \u0000 delimiter by using a structural key.
store_path = root / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java'
store = store_path.read_text()
old = '''        Map<String, AuditArchiveReceipt> unique = new LinkedHashMap<>();
        for (AuditArchiveReceipt receipt : receipts) {
            if (receipt == null) throw new IllegalArgumentException("archive receipt must not be null");
            String key = receipt.destination() + "\\u0000" + receipt.auditId();
            AuditArchiveReceipt previous = unique.putIfAbsent(key, receipt);
'''
new = '''        Map<ReceiptKey, AuditArchiveReceipt> unique = new LinkedHashMap<>();
        for (AuditArchiveReceipt receipt : receipts) {
            if (receipt == null) throw new IllegalArgumentException("archive receipt must not be null");
            ReceiptKey key = new ReceiptKey(receipt.destination(), receipt.auditId());
            AuditArchiveReceipt previous = unique.putIfAbsent(key, receipt);
'''
if store.count(old) != 1:
    raise SystemExit(f'JdbcAuditTrailStore receipt-key anchor mismatch: {store.count(old)}')
store = store.replace(old, new, 1)
old_record = '    private record ExistingReceipt(String contentSha256, String archiveRef) { }\n\n'
new_record = '''    private record ReceiptKey(String destination, String auditId) { }
    private record ExistingReceipt(String contentSha256, String archiveRef) { }

'''
if store.count(old_record) != 1:
    raise SystemExit(f'JdbcAuditTrailStore nested-record anchor mismatch: {store.count(old_record)}')
store_path.write_text(store.replace(old_record, new_record, 1))

# The FK column is VARCHAR(36), so validate at the model boundary instead of relying on DB truncation/errors.
receipt_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditArchiveReceipt.java'
receipt = receipt_path.read_text()
receipt = receipt.replace(
        'if (normalized.isEmpty() || normalized.length() > 64) {\n            throw new IllegalArgumentException("audit_id must be between 1 and 64 characters");\n',
        'if (normalized.isEmpty() || normalized.length() > 36) {\n            throw new IllegalArgumentException("audit_id must be between 1 and 36 characters");\n',
        1)
receipt_path.write_text(receipt)

# New JDBC tests use List and assertThatThrownBy.
test_path = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java'
test = test_path.read_text()
old_import = 'import static org.assertj.core.api.Assertions.assertThat;\n'
new_import = '''import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
'''
if test.count(old_import) != 1:
    raise SystemExit('JdbcAuditTrailStoreTest assert import anchor mismatch')
test = test.replace(old_import, new_import, 1)
old_util = 'import java.sql.SQLFeatureNotSupportedException;\nimport java.util.logging.Logger;\n'
new_util = '''import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.logging.Logger;
'''
if test.count(old_util) != 1:
    raise SystemExit('JdbcAuditTrailStoreTest util import anchor mismatch')
test_path.write_text(test.replace(old_util, new_util, 1))
