from pathlib import Path

path = Path('.github/workflows/native-image.yml')
text = path.read_text()
old = '''          timeout 8s core/target/clever >/tmp/clever-native-startup.txt 2>&1
          status=$?
          set -e
          # 124 means the server stayed alive for the bounded smoke window. Any earlier
          # exit fails: startup configuration and closed-world failures are both release blockers.
'''
new = '''          timeout --kill-after=10s 8s core/target/clever >/tmp/clever-native-startup.txt 2>&1
          status=$?
          set -e
          # 124 means the server stayed alive for the 8-second smoke window and then
          # completed graceful shutdown before the 10-second hard-kill deadline. Any
          # earlier exit or forced kill fails: startup, shutdown and closed-world failures
          # are all release blockers.
'''
if old not in text:
    raise SystemExit('native smoke block not found')
path.write_text(text.replace(old, new, 1))
