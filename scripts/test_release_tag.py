import contextlib
import io
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import release_tag as rt  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent


class VersionFromRefTest(unittest.TestCase):
    def test_release_request_tags_yield_their_version(self):
        for ref, version in (
            ("refs/tags/release/v0.4.0", "0.4.0"),
            ("refs/tags/release/v1.10.3", "1.10.3"),
            ("refs/tags/release/v0.3.202612130900", "0.3.202612130900"),
        ):
            with self.subTest(ref=ref):
                self.assertEqual(version, rt.version_from_ref(ref))

    def test_anything_else_is_rejected(self):
        for ref in (
            "refs/tags/v0.4.0",  # the SwiftPM version tag is created by the workflow, never pushed
            "refs/tags/release/0.4.0",
            "refs/tags/release/v0.4",
            "refs/tags/release/v0.4.0-rc.1",
            "refs/tags/release/v0.04.0",
            "refs/tags/release/v0.4.0 ",
            "refs/tags/release/v0.4.0/x",
            "refs/heads/release/v0.4.0",
            "release/v0.4.0",
            "",
        ):
            with self.subTest(ref=ref):
                with self.assertRaises(rt.ReleaseTagError):
                    rt.version_from_ref(ref)

    def test_workflow_filter_and_helper_accept_the_same_shape(self):
        # The on.push.tags filter in the publish workflow must stay in step with RELEASE_TAG_REF.
        workflow = (ROOT / ".github/workflows/publish-github-packages.yml").read_text(encoding="utf-8")

        self.assertIn("- 'release/v[0-9]+.[0-9]+.[0-9]+'", workflow)


class ResolveTest(unittest.TestCase):
    def test_tag_push_releases_the_tag_version(self):
        self.assertEqual(
            {"version": "0.4.0", "tag": "v0.4.0", "mode": "release"},
            rt.resolve("refs/tags/release/v0.4.0", False, "", ""),
        )

    def test_dry_run_from_a_tag_is_a_rehearsal_of_that_version(self):
        self.assertEqual("rehearsal", rt.resolve("refs/tags/release/v0.4.0", True, "", "")["mode"])

    def test_matching_version_input_is_accepted_and_a_different_one_rejected(self):
        self.assertEqual("0.4.0", rt.resolve("refs/tags/release/v0.4.0", False, "0.4.0", "")["version"])
        with self.assertRaisesRegex(rt.ReleaseTagError, "does not match"):
            rt.resolve("refs/tags/release/v0.4.0", False, "0.4.1", "")

    def test_master_publishes_nothing(self):
        with self.assertRaisesRegex(rt.ReleaseTagError, "not allowed"):
            rt.resolve("refs/heads/master", False, "0.4.0", "0.3.0")

    def test_master_dry_run_uses_the_input_or_the_default_version(self):
        self.assertEqual(
            {"version": "0.9.1", "tag": "v0.9.1", "mode": "rehearsal"},
            rt.resolve("refs/heads/master", True, "0.9.1", "0.3.0"),
        )
        self.assertEqual("0.3.0", rt.resolve("refs/heads/master", True, "", "0.3.0")["version"])

    def test_master_dry_run_rejects_a_malformed_version(self):
        for version in ("0.4", "v0.4.0", "0.4.0-SNAPSHOT"):
            with self.subTest(version=version):
                with self.assertRaises(rt.ReleaseTagError):
                    rt.resolve("refs/heads/master", True, version, "0.3.0")

    def test_other_refs_are_rejected_even_for_dry_runs(self):
        for ref in ("refs/heads/feature", "refs/tags/v0.4.0", "refs/pull/1/merge"):
            with self.subTest(ref=ref):
                with self.assertRaises(rt.ReleaseTagError):
                    rt.resolve(ref, True, "0.4.0", "0.3.0")


class ShouldMirrorTest(unittest.TestCase):
    def package(self, version):
        return f'// swift-tools-version: 5.9\nimport PackageDescription\n\nlet version = "{version}"\n'

    def test_newer_release_is_mirrored(self):
        for current, version in (("0.3.202612120831", "0.4.0"), ("0.4.0", "0.4.1"), ("0.9.9", "1.0.0")):
            with self.subTest(current=current, version=version):
                self.assertTrue(rt.should_mirror(version, self.package(current))[0])

    def test_older_or_equal_release_is_not_mirrored(self):
        # A patch on an older line (or a re-run) must not regress master's Package.swift.
        for current, version in (("0.4.0", "0.3.1"), ("0.4.0", "0.4.0"), ("0.3.202612120831", "0.3.1")):
            with self.subTest(current=current, version=version):
                self.assertFalse(rt.should_mirror(version, self.package(current))[0])

    def test_unreadable_branch_version_is_replaced(self):
        self.assertTrue(rt.should_mirror("0.4.0", "let package = Package()\n")[0])

    def test_repository_package_swift_version_is_readable(self):
        package_swift = (ROOT / "Package.swift").read_text(encoding="utf-8")

        self.assertIsNotNone(rt.swift_package_version(package_swift))


class CliTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self._tmp.name)
        self.output = self.dir / "github_output"
        self.gradle = self.dir / "gradle.properties"
        self.gradle.write_text("GROUP=com.anotherball\nVERSION_NAME=0.3.0\n", encoding="utf-8")

    def tearDown(self):
        self._tmp.cleanup()

    def main(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = rt.main(list(argv))
        return code, out.getvalue(), err.getvalue()

    def test_resolve_writes_outputs_for_a_tag(self):
        code, out, _ = self.main(
            "resolve", "--ref", "refs/tags/release/v0.4.0", "--dry-run", "false",
            "--gradle-properties", str(self.gradle), "--github-output", str(self.output),
        )

        self.assertEqual(0, code)
        self.assertIn("release: version 0.4.0", out)
        self.assertEqual("version=0.4.0\ntag=v0.4.0\nmode=release\n", self.output.read_text(encoding="utf-8"))

    def test_resolve_reads_the_default_version_for_a_master_rehearsal(self):
        code, _, _ = self.main(
            "resolve", "--ref", "refs/heads/master", "--dry-run", "true",
            "--gradle-properties", str(self.gradle), "--github-output", str(self.output),
        )

        self.assertEqual(0, code)
        self.assertIn("version=0.3.0\n", self.output.read_text(encoding="utf-8"))

    def test_resolve_failure_writes_no_outputs(self):
        code, _, err = self.main(
            "resolve", "--ref", "refs/heads/master", "--dry-run", "",
            "--gradle-properties", str(self.gradle), "--github-output", str(self.output),
        )

        self.assertEqual(1, code)
        self.assertIn("not allowed", err)
        self.assertFalse(self.output.exists())

    def test_should_mirror_writes_its_decision(self):
        package = self.dir / "Package.swift"
        package.write_text('let version = "0.4.0"\n', encoding="utf-8")

        code, _, _ = self.main(
            "should-mirror", "--version", "0.3.1", "--package-swift", str(package),
            "--github-output", str(self.output),
        )

        self.assertEqual(0, code)
        self.assertEqual("mirror=false\n", self.output.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
