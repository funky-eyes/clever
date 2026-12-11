"""Keep the four localized Docker entry points on the same trial path."""
from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[2]
GUIDES = ROOT / 'examples' / 'docker-quickstart'
LANGUAGE_READMES = ('README.md', 'README.zh-CN.md', 'README.ja-JP.md', 'README.ko-KR.md')
SHARED_COMMANDS = (
    './examples/docker-quickstart/run.sh',
    'python3 examples/docker-quickstart/smoke.py',
    'docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call',
)


class DockerQuickstartDocsTest(unittest.TestCase):
    def test_language_entries_and_operational_commands_match(self):
        for name in LANGUAGE_READMES:
            with self.subTest(name=name):
                root_readme = (ROOT / name).read_text(encoding='utf-8')
                guide = (GUIDES / name).read_text(encoding='utf-8')
                self.assertIn(f'(examples/docker-quickstart/{name})', root_readme)
                for other in LANGUAGE_READMES:
                    self.assertIn(f']({other})', guide)
                for command in SHARED_COMMANDS:
                    self.assertIn(command, guide)
                for url in re.findall(r'\]\(([^)]+)\)', guide):
                    if not url.startswith(('http://', 'https://', '#')):
                        self.assertTrue((GUIDES / url.split('#', 1)[0]).is_file(), url)


if __name__ == '__main__':
    unittest.main()
