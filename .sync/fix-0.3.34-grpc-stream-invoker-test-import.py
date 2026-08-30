from pathlib import Path
path = Path('core/src/test/java/icu/funkye/clever/grpc/GrpcDynamicInvokerTest.java')
text = path.read_text()
anchor = 'import com.fasterxml.jackson.databind.ObjectMapper;\n'
if anchor not in text:
    raise SystemExit('ObjectMapper import anchor not found')
if 'import com.fasterxml.jackson.databind.JsonNode;\n' not in text:
    text = text.replace(anchor, 'import com.fasterxml.jackson.databind.JsonNode;\n' + anchor, 1)
path.write_text(text)
