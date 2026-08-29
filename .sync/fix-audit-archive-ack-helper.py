from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java')
text = path.read_text()
old = '''import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
'''
new = '''import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
'''
if text.count(old) != 1:
    raise SystemExit(f'AuditApiTest Jackson import anchor mismatch: {text.count(old)}')
path.write_text(text.replace(old, new, 1))
