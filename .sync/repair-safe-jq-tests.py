from pathlib import Path
import sys

path = Path(sys.argv[1])
text = path.read_text(encoding='utf-8')
old = 'new JqFilterSettings(Duration.ofMillis(300), 1, 1024 * 1024)'
new = 'new JqFilterSettings(Duration.ofMillis(1500), 1, 1024 * 1024)'
if text.count(old) != 1:
    raise SystemExit(f'expected one timeout fixture anchor, got {text.count(old)}')
path.write_text(text.replace(old, new, 1), encoding='utf-8')
