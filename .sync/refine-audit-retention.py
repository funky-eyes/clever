from pathlib import Path

service_path = Path("core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java")
service = service_path.read_text()
old = '''        } catch (Throwable t) {
            LOG.warn("Audit retention cleanup failed; the next scheduled run will retry", t);
        }
'''
new = '''        } catch (Exception e) {
            LOG.warn("Audit retention cleanup failed; the next scheduled run will retry", e);
        }
'''
if old not in service:
    raise SystemExit("AuditRetentionService catch block not found")
service_path.write_text(service.replace(old, new, 1))
