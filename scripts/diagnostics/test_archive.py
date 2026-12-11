import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch
from archive import download_for_build, inspect, package, publish

class ArchiveTests(unittest.TestCase):
    def test_deterministic_and_allowlisted(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root/'mapping.txt').write_text('# pg_map_id: abcdef123\nA -> a:\n')
            (root/'credentials.txt').write_text('not an archive input')
            first = package(root, root/'a', '0.5.0', 'a'*40)
            second = package(root, root/'b', '0.5.0', 'a'*40)
            self.assertEqual(first.read_bytes(), second.read_bytes())
            self.assertEqual(inspect(first)['mappingId'], 'abcdef123')
            with zipfile.ZipFile(first) as z:
                self.assertEqual(set(z.namelist()), {'manifest.json', 'mapping.txt'})
    def test_tampering_is_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root/'mapping.txt').write_text('# pg_map_id: abcdef123\n')
            archive = package(root, root/'out', '0.5.0', 'a'*40)
            with zipfile.ZipFile(archive) as z: manifest = z.read('manifest.json')
            with zipfile.ZipFile(archive, 'w') as z:
                z.writestr('manifest.json', manifest)
                z.writestr('mapping.txt', '# pg_map_id: 111111111\n')
            with self.assertRaises(ValueError): inspect(archive)

    def test_unlisted_and_duplicate_members_are_rejected(self):
        for member in ('credentials.txt', 'mapping.txt'):
            with self.subTest(member=member), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                (root/'mapping.txt').write_text('# pg_map_id: abcdef123\n')
                archive = package(root, root/'out', '0.5.0', 'a'*40)
                with zipfile.ZipFile(archive, 'a') as z:
                    z.writestr(member, 'unexpected')
                with self.assertRaises(ValueError): inspect(archive)

    def test_native_changes_preserve_mapping_archive(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root/'mapping.txt').write_text('# pg_map_id: abcdef123\n')
            library = root/'native/build/obj/arm64-v8a/libmacrion.so'
            library.parent.mkdir(parents=True)
            library.write_bytes(b'first native build')
            first = package(root, root/'first', '0.5.0', 'a'*40, root/'native')
            library.write_bytes(b'second native build')
            second = package(root, root/'second', '0.5.0', 'a'*40, root/'native')
            self.assertEqual(first.read_bytes(), second.read_bytes())
            one = next(first.parent.glob('native-*.zip'))
            two = next(second.parent.glob('native-*.zip'))
            self.assertNotEqual(one.name, two.name)
            self.assertIn('native/arm64-v8a/libmacrion.so', inspect(two)['files'])

    def test_shared_mapping_id_keeps_each_version_and_rejects_replacements(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            identity = 'abcdef123'
            mapping = root / 'mapping.txt'
            mapping.write_text(f'# pg_map_id: {identity}\nFirst -> a:\n')
            first = package(root, root / 'first', '0.7.6', 'a' * 40)
            mapping.write_text(f'# pg_map_id: {identity}\nSecond -> a:\n')
            second = package(root, root / 'second', '0.7.7', 'b' * 40)
            assets = {'diagnostics.zip': first.read_bytes()}

            def release(*args, check=True):
                self.assertEqual(args[2], f'r8-{identity}')
                if args[1] == 'download':
                    name = args[args.index('--pattern') + 1]
                    if name not in assets:
                        if check:
                            raise subprocess.CalledProcessError(1, args)
                        return subprocess.CompletedProcess(args, 1)
                    directory = Path(args[args.index('--dir') + 1])
                    (directory / name).write_bytes(assets[name])
                elif args[1] == 'upload':
                    asset = Path(args[3])
                    self.assertNotIn(asset.name, assets)
                    assets[asset.name] = asset.read_bytes()
                else:
                    self.assertEqual(args[1], 'view')
                return subprocess.CompletedProcess(args, 0)

            with patch('archive.gh', side_effect=release):
                missing_dir = root / 'missing'
                missing_dir.mkdir()
                with self.assertRaises(subprocess.CalledProcessError):
                    download_for_build(identity, '0.7.7', missing_dir)

                publish(second)
                publish(second)
                for version, expected in (('0.7.6', first), ('0.7.7', second)):
                    download_dir = root / version
                    download_dir.mkdir()
                    downloaded = download_for_build(identity, version, download_dir)
                    self.assertEqual(downloaded.read_bytes(), expected.read_bytes())

                mapping.write_text(f'# pg_map_id: {identity}\nThird -> a:\n')
                replacement = package(root, root / 'replacement', '0.7.7', 'c' * 40)
                with self.assertRaisesRegex(ValueError, 'Archive verification failed'):
                    publish(replacement)

            self.assertEqual(assets, {
                'diagnostics.zip': first.read_bytes(),
                'diagnostics-v0.7.7.zip': second.read_bytes(),
            })

if __name__ == '__main__': unittest.main()
