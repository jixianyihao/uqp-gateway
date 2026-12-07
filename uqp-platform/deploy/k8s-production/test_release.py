import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

import release


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def write_sample(self):
        jar = self.root / "bd-cli.jar"
        with zipfile.ZipFile(jar, "w") as z:
            z.writestr("META-INF/MANIFEST.MF", "Main-Class: io.trino.cli.Trino\n")
        receipt = {"releaseTag": "t", "images": [{"reference": name + ":t"} for name in release.IMAGES],
                   "cli": release.cli_info(jar)}
        release.save_json(self.root / "release-manifest.json", receipt)
        release.write_checksums(self.root)

    def test_checksums_and_unlisted_files(self):
        self.write_sample()
        with contextlib.redirect_stdout(io.StringIO()):
            release.verify(self.root)
        (self.root / "unlisted").write_bytes(b"file")
        with self.assertRaisesRegex(ValueError, "every file"):
            release.verify(self.root)

    def test_modified_cli(self):
        self.write_sample()
        with (self.root / "bd-cli.jar").open("ab") as f:
            f.write(b"changed")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch"):
            release.verify(self.root)

    def test_cli_cannot_embed_developer_ca(self):
        self.write_sample()
        with zipfile.ZipFile(self.root / "bd-cli.jar", "a") as z:
            z.writestr("uqp-ca.crt", b"dummy")
        with self.assertRaisesRegex(ValueError, "embedded"):
            release.cli_info(self.root / "bd-cli.jar")

    def test_archive_must_be_listed_in_receipt(self):
        self.write_sample()
        (self.root / "images.tar").write_bytes(b"fixture")
        release.write_checksums(self.root)
        with self.assertRaisesRegex(ValueError,"presence"):
            release.verify(self.root)

    def test_git_archive_uses_commit_even_in_dirty_checkout(self):
        repo = self.root / "repo"
        repo.mkdir()
        def git(*args):
            return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()
        git("init", "-q")
        for module in ["trino-gateway", "uqp-platform"]:
            (repo / module).mkdir()
            (repo / module / "source").write_text("committed", encoding="utf-8")
        git("add", "--", "trino-gateway", "uqp-platform")
        git("-c", "user.name=UQP", "-c", "user.email=uqp@example.invalid","commit", "-qm", "fixture")
        (repo / "trino-gateway/source").write_text("unstaged", encoding="utf-8")
        (repo / "uqp-platform/.generated").mkdir()
        (repo / "uqp-platform/.generated/token").write_bytes(b"test")
        (repo / "uqp-platform/target").mkdir()
        (repo / "uqp-platform/target/out").write_bytes(b"test")
        out = self.root / "stage"
        out.mkdir()
        src, commit, tree = release.source_export(repo, "HEAD", out)
        self.assertEqual(commit, git("rev-parse", "HEAD"))
        self.assertEqual(tree, git("rev-parse", "HEAD^{tree}"))
        self.assertEqual((src / "trino-gateway/source").read_bytes(), b"committed")
        self.assertFalse((src / "uqp-platform/.generated").exists())
        self.assertFalse((src / "uqp-platform/target").exists())

    def test_refuses_cleanup_outside_scratch_root(self):
        with self.assertRaises(ValueError):
            release.remove_scratch(self.root, self.root, "uqp-release-work-")
        self.assertTrue(self.root.exists())

    def test_stock_build_uses_linux_shell_script(self):
        repo_root = Path(__file__).resolve().parents[3]
        build_script = repo_root / release.STOCK_BUILD_SCRIPT
        self.assertTrue(build_script.is_file(), f"Missing {build_script}")
        self.assertTrue((build_script.stat().st_mode & 0o111) != 0, f"Not executable: {build_script}")
        source = Path(release.__file__).read_text(encoding="utf-8")
        self.assertNotIn("build.ps1", source)
        self.assertNotIn("pwsh", source)


if __name__ == "__main__":
    unittest.main()
