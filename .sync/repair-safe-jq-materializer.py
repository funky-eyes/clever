from pathlib import Path
import sys

path = Path(sys.argv[1])
text = path.read_text(encoding='utf-8')
old = """    if text.count(old) != 1:\n        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')\n    write(path, text.replace(old, new, 1))\n"""
new = """    if text.count(old) < 1:\n        raise SystemExit(f'anchor not found in {path}: {old[:120]!r}')\n    write(path, text.replace(old, new, 1))\n"""
if old not in text:
    raise SystemExit('replace_once helper anchor missing')
text = text.replace(old, new, 1)
text = text.replace(
    '        } catch (BusyException | TimeoutException | OutputLimitException | JqExecutionException known) {',
    '        } catch (TimeoutException | OutputLimitException | JqExecutionException known) {',
    1)
text = text.replace('import java.util.concurrent.TimeoutException;\\n', '', 1)
path.write_text(text, encoding='utf-8')
