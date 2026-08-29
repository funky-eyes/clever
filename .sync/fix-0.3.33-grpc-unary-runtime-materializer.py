from pathlib import Path

path = Path('/tmp/implement-0.3.33-grpc-unary-runtime.py')
text = path.read_text(encoding='utf-8')
old = 'snapshot.descriptorSetB64()'
if old not in text:
    raise SystemExit('descriptor accessor repair anchor not found')
text = text.replace(old, 'snapshot.descriptorSetBase64()')
path.write_text(text, encoding='utf-8')
