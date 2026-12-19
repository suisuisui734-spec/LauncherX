import hashlib
import json
import os
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import slim_bundled_imagefs as slimmer


def digest(data):
    return hashlib.sha256(data).hexdigest()


def add_directory(archive, name):
    info = tarfile.TarInfo(name)
    info.type = tarfile.DIRTYPE
    info.mode = 0o755
    archive.addfile(info)


def add_file(archive, name, data, mode=0o644):
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mode = mode
    import io
    archive.addfile(info, io.BytesIO(data))


class SafeImageFsSlimmingTests(unittest.TestCase):
    def make_archive(self, path):
        large_docs = os.urandom(1024 * 1024)
        man_page = os.urandom(128 * 1024)
        library = b"ELF-like runtime library payload\x00" * 400
        locale = b"locale-data-must-remain\x00"

        with tarfile.open(path, "w:xz", format=tarfile.PAX_FORMAT) as archive:
            add_directory(archive, ".")
            add_directory(archive, "usr")
            add_directory(archive, "usr/share")
            add_directory(archive, "usr/share/doc")
            add_directory(archive, "usr/share/doc/pkg")
            add_file(archive, "usr/share/doc/pkg/readme.bin", large_docs)
            add_file(archive, "usr/share/doc/pkg/hardlink-target.bin", b"link-target")
            hardlink = tarfile.TarInfo("usr/share/doc/pkg/hardlink-alias.bin")
            hardlink.type = tarfile.LNKTYPE
            hardlink.linkname = "usr/share/doc/pkg/hardlink-target.bin"
            hardlink.mode = 0o644
            archive.addfile(hardlink)
            symlink = tarfile.TarInfo("usr/share/doc/pkg/doc-link")
            symlink.type = tarfile.SYMTYPE
            symlink.linkname = "readme.bin"
            archive.addfile(symlink)
            add_directory(archive, "usr/share/man")
            add_directory(archive, "usr/share/man/man1")
            add_file(archive, "usr/share/man/man1/manual.bin", man_page)
            add_directory(archive, "usr/lib")
            add_file(archive, "usr/lib/libkeep.so", library, 0o755)
            add_file(archive, "usr/lib/libunused.a", b"static archive" * 100)
            add_directory(archive, "system")
            add_directory(archive, "system/lib64")
            add_file(archive, "system/lib64/libc.so", b"guest-root libc payload")
            absolute_link = tarfile.TarInfo("usr/lib/libc.so")
            absolute_link.type = tarfile.SYMTYPE
            absolute_link.linkname = "/system/lib64/libc.so"
            archive.addfile(absolute_link)
            add_directory(archive, "usr/bin")
            runtime_link = tarfile.TarInfo("usr/bin/libkeep.so")
            runtime_link.type = tarfile.SYMTYPE
            runtime_link.linkname = "../lib/libkeep.so"
            archive.addfile(runtime_link)
            add_directory(archive, "usr/share/locale")
            add_directory(archive, "usr/share/locale/en")
            add_file(archive, "usr/share/locale/en/app.mo", locale)

        return {
            "readme": large_docs,
            "manual": man_page,
            "library": library,
            "locale": locale,
        }

    def test_main_prunes_only_runtime_safe_profile_and_keeps_extras_unchanged(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "assets" / "imagefs"
            root.mkdir(parents=True)
            base = root / "imagefs_bionic.txz"
            extras = root / "extras.tzst"
            contents = self.make_archive(base)
            extras_bytes = b"extras archive must stay byte-identical\x00" * 1024
            extras.write_bytes(extras_bytes)
            manifest = {
                "schema": 1,
                "bundled": True,
                "assets": {
                    base.name: {
                        "size_bytes": base.stat().st_size,
                        "sha256": slimmer.sha256_file(base),
                        "source_url": "https://downloads.gamenative.app/imagefs_bionic.txz",
                    },
                    extras.name: {
                        "size_bytes": len(extras_bytes),
                        "sha256": digest(extras_bytes),
                        "source_url": "https://downloads.gamenative.app/container_files/extras.tzst",
                    },
                },
            }
            (root / "manifest.json").write_text(json.dumps(manifest))
            original_base_size = base.stat().st_size
            original_extras_hash = digest(extras_bytes)

            with patch.object(slimmer, "ROOT", root):
                slimmer.main()

            self.assertLess(base.stat().st_size, original_base_size)
            self.assertEqual(digest(extras.read_bytes()), original_extras_hash)
            updated = json.loads((root / "manifest.json").read_text())
            self.assertEqual(updated["assets"][extras.name]["slimming"], "preserved-byte-identically")
            self.assertEqual(
                updated["assets"][base.name]["sha256"],
                slimmer.sha256_file(base),
            )

            with tarfile.open(base, "r:xz") as archive:
                members = {member.name: member for member in archive.getmembers()}
                self.assertNotIn("usr/share/doc/pkg/readme.bin", members)
                self.assertNotIn("usr/share/doc/pkg/hardlink-target.bin", members)
                self.assertNotIn("usr/share/doc/pkg/hardlink-alias.bin", members)
                self.assertNotIn("usr/share/doc/pkg/doc-link", members)
                self.assertNotIn("usr/share/man/man1/manual.bin", members)
                self.assertNotIn("usr/lib/libunused.a", members)
                self.assertIn("usr/lib/libkeep.so", members)
                self.assertIn("usr/lib/libc.so", members)
                self.assertEqual(members["usr/lib/libc.so"].linkname, "/system/lib64/libc.so")
                self.assertIn("system/lib64/libc.so", members)
                self.assertIn("usr/bin/libkeep.so", members)
                self.assertIn("usr/share/locale/en/app.mo", members)
                self.assertEqual(archive.extractfile(members["usr/lib/libkeep.so"]).read(), contents["library"])
                self.assertEqual(archive.extractfile(members["usr/share/locale/en/app.mo"]).read(), contents["locale"])
                self.assertEqual(members["usr/bin/libkeep.so"].linkname, "../lib/libkeep.so")

    def test_unsafe_archive_path_fails_without_modifying_original(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "unsafe.txz"
            with tarfile.open(path, "w:xz") as archive:
                add_file(archive, "../escape", b"must not escape")
            before = slimmer.sha256_file(path)
            with self.assertRaises(slimmer.SlimError):
                slimmer.slim_base_archive(path)
            self.assertEqual(slimmer.sha256_file(path), before)

    def test_absolute_symlink_that_escapes_guest_root_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "unsafe-link.txz"
            with tarfile.open(path, "w:xz") as archive:
                link = tarfile.TarInfo("usr/lib/escape")
                link.type = tarfile.SYMTYPE
                link.linkname = "/../../outside"
                archive.addfile(link)
            before = slimmer.sha256_file(path)
            with self.assertRaises(slimmer.SlimError):
                slimmer.slim_base_archive(path)
            self.assertEqual(slimmer.sha256_file(path), before)


if __name__ == "__main__":
    unittest.main()
