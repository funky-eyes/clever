"""Regression coverage for ambiguous archive entries in GA legal verification."""
from io import BytesIO
from pathlib import Path
import stat
import sys
import tarfile
import tempfile
import unittest
import warnings
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_release_legal import VerificationError, verify, digest

LICENSE = ("Sample source license for archive safety tests.\n" * 5).encode()
NOTICE = b"Copyright Example 2026\nTest only\n"


class LegalArchiveSafetyTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / 'LICENSE').write_bytes(LICENSE)
        (self.root / 'NOTICE').write_bytes(NOTICE)
        self.hashes = {'LICENSE': digest(LICENSE), 'NOTICE': digest(NOTICE)}

    def archive(self, name, extras=(), tar=False):
        path = self.root / name
        if tar:
            with tarfile.open(path, 'w:gz') as f:
                for name, data in [('pkg/LICENSE', LICENSE), ('pkg/NOTICE', NOTICE), *extras]:
                    info = tarfile.TarInfo(name)
                    info.size = len(data)
                    f.addfile(info, BytesIO(data))
        else:
            with zipfile.ZipFile(path, 'w') as f:
                for name, data in [('pkg/LICENSE', LICENSE), ('pkg/NOTICE', NOTICE), *extras]:
                    with warnings.catch_warnings():
                        warnings.simplefilter('ignore', UserWarning)
                        f.writestr(name, data)
        return path

    def test_duplicate_nonlegal_zip_entries_fail(self):
        path = self.archive('duplicates.zip', [('pkg/readme.txt', b'a'), ('pkg/readme.txt', b'b')])
        with self.assertRaisesRegex(VerificationError, 'duplicate archive entry'):
            verify(self.root, [path], self.hashes, True)

    def test_duplicate_nonlegal_tar_entries_fail(self):
        path = self.archive('duplicates.tar.gz', [('pkg/config', b'a'), ('pkg/config', b'b')], tar=True)
        with self.assertRaisesRegex(VerificationError, 'duplicate archive entry'):
            verify(self.root, [path], self.hashes, True)

    def test_zip_symlink_disguised_as_directory_fails(self):
        path = self.root / 'fake-directory.zip'
        with zipfile.ZipFile(path, 'w') as f:
            f.writestr('pkg/LICENSE', LICENSE)
            f.writestr('pkg/NOTICE', NOTICE)
            disguised = zipfile.ZipInfo('pkg/links/')
            disguised.create_system = 3
            disguised.external_attr = (stat.S_IFLNK | 0o777) << 16
            f.writestr(disguised, '../outside')
        with self.assertRaisesRegex(VerificationError, 'non-regular archive entry'):
            verify(self.root, [path], self.hashes, True)

    def test_dot_segment_and_repeated_slash_paths_fail(self):
        for name in ('pkg//config', 'pkg/./config'):
            with self.subTest(name=name):
                archive = self.archive('ambiguous.zip', [(name, b'config')])
                with self.assertRaisesRegex(VerificationError, 'Unsafe archive member'):
                    verify(self.root, [archive], self.hashes, True)

    def test_canonical_directory_entries_are_allowed(self):
        path = self.root / 'with-dirs.zip'
        with zipfile.ZipFile(path, 'w') as f:
            f.writestr('pkg/', b'')
            f.writestr('pkg/LICENSE', LICENSE)
            f.writestr('pkg/NOTICE', NOTICE)
        self.assertEqual('PACKAGE_CONSISTENCY_PASS',
                         verify(self.root, [path], self.hashes, True)['verdict'])
        path = self.root / 'with-dirs.tar.gz'
        with tarfile.open(path, 'w:gz') as f:
            directory = tarfile.TarInfo('pkg/')
            directory.type = tarfile.DIRTYPE
            f.addfile(directory)
            for name, data in [('pkg/LICENSE', LICENSE), ('pkg/NOTICE', NOTICE)]:
                info = tarfile.TarInfo(name)
                info.size = len(data)
                f.addfile(info, BytesIO(data))
        self.assertEqual('PACKAGE_CONSISTENCY_PASS',
                         verify(self.root, [path], self.hashes, True)['verdict'])

    def test_tar_nonlegal_special_members_fail(self):
        for kind in (tarfile.CHRTYPE, tarfile.FIFOTYPE, tarfile.SYMTYPE):
            with self.subTest(kind=kind):
                path = self.root / 'special.tar.gz'
                with tarfile.open(path, 'w:gz') as f:
                    for name, data in [('pkg/LICENSE', LICENSE), ('pkg/NOTICE', NOTICE)]:
                        info = tarfile.TarInfo(name)
                        info.size = len(data)
                        f.addfile(info, BytesIO(data))
                    info = tarfile.TarInfo('pkg/nonlegal-entry')
                    info.type = kind
                    if kind == tarfile.SYMTYPE:
                        info.linkname = 'target'
                    f.addfile(info)
                with self.assertRaisesRegex(VerificationError, 'non-regular archive entry'):
                    verify(self.root, [path], self.hashes, True)

    def test_zip_directory_payload_must_be_empty(self):
        path = self.root / 'nonempty-directory.zip'
        with zipfile.ZipFile(path, 'w') as f:
            f.writestr('pkg/LICENSE', LICENSE)
            f.writestr('pkg/NOTICE', NOTICE)
            f.writestr('pkg/unexpected/', b'payload')
        with self.assertRaisesRegex(VerificationError, 'invalid directory entry'):
            verify(self.root, [path], self.hashes, True)

    def test_canonical_archives_still_pass(self):
        for name, is_tar in [('normal.zip', False), ('normal.tar.gz', True)]:
            with self.subTest(name=name):
                path = self.archive(name, [('pkg/README', b'normal')], tar=is_tar)
                self.assertEqual('PACKAGE_CONSISTENCY_PASS',
                                 verify(self.root, [path], self.hashes, True)['verdict'])


if __name__ == '__main__':
    unittest.main()
