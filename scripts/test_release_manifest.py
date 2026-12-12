import contextlib
import copy
import io
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import release_manifest as rm  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
GOLDEN = pathlib.Path(__file__).resolve().parent / "fixtures" / "release_manifest" / "golden-manifest.json"
GENERATOR = ROOT / "scripts" / "generate-package-swift.py"
SOURCE_SHA = "1" * 40
VERSION = "0.3.202612120000"
FRAMEWORKS = ["KMPFaceLink", "KMPFaceLinkAvatar"]
MODULES = ["kmp-facelink", "kmp-facelink-avatar"]


def fixture_bytes(name):
    # Synthetic stand-ins for XCFramework zips; the golden manifest records their hashes.
    return f"{name} synthetic fixture bytes\n".encode()


def release_json(manifest, draft=True):
    return {
        "id": 1,
        "tag_name": manifest["tag"],
        "draft": draft,
        "assets": [
            {
                "id": 1000 + index,
                "name": entry["file"],
                "url": f"https://api.github.com/repos/o/r/releases/assets/{1000 + index}",
                "size": entry["size"],
                "state": "uploaded",
                "digest": f"sha256:{entry['sha256']}",
            }
            for index, entry in enumerate(manifest["xcframeworks"])
        ]
        + [
            {
                "id": 2000,
                "name": "release-manifest.json",
                "url": "https://api.github.com/repos/o/r/releases/assets/2000",
                "size": 1,
                "state": "uploaded",
                "digest": "sha256:" + "0" * 64,
            }
        ],
    }


class Workspace(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self._tmp.name)
        self.zips = self.dir / "zips"
        self.zips.mkdir()
        for name in FRAMEWORKS:
            (self.zips / f"{name}{rm.ZIP_SUFFIX}").write_bytes(fixture_bytes(name))

    def tearDown(self):
        self._tmp.cleanup()

    def manifest(self):
        return rm.create_manifest(SOURCE_SHA, VERSION, self.zips, MODULES, FRAMEWORKS)

    def write_manifest(self, manifest):
        path = self.dir / "release-manifest.json"
        path.write_bytes(rm.canonical_bytes(manifest))
        return path


class CreateTest(Workspace):
    def test_matches_golden_manifest_bytes(self):
        self.assertEqual(GOLDEN.read_bytes(), rm.canonical_bytes(self.manifest()))

    def test_serialization_and_digest_are_deterministic(self):
        first, second = self.manifest(), self.manifest()

        self.assertEqual(rm.canonical_bytes(first), rm.canonical_bytes(second))
        self.assertEqual(
            "713c049ad21cf0d97cc966fdcbd8523b703d1049cb443dd9942f04a065e5b2e3",
            rm.manifest_digest(first),
        )

    def test_binary_change_changes_the_digest(self):
        before = rm.manifest_digest(self.manifest())
        (self.zips / "KMPFaceLink.xcframework.zip").write_bytes(b"rebuilt\n")

        self.assertNotEqual(before, rm.manifest_digest(self.manifest()))

    def test_missing_expected_zip_fails(self):
        (self.zips / "KMPFaceLinkAvatar.xcframework.zip").unlink()

        with self.assertRaisesRegex(rm.ManifestError, "missing XCFramework zip"):
            self.manifest()

    def test_unexpected_zip_fails(self):
        (self.zips / "KMPFaceLinkExtra.xcframework.zip").write_bytes(b"x")

        with self.assertRaisesRegex(rm.ManifestError, "unexpected XCFramework zip"):
            self.manifest()

    def test_reads_module_inventory_and_matrix_from_the_repository(self):
        modules = rm.publishable_modules((ROOT / "build.gradle.kts").read_text())
        included = rm.included_projects((ROOT / "settings.gradle.kts").read_text())
        frameworks = rm.expected_frameworks(
            (ROOT / ".github/workflows/publish-github-packages.yml").read_text()
        )

        self.assertIn("kmp-facelink", modules)
        self.assertIn("kmp-facelink-bom", modules)
        self.assertEqual([], sorted(set(modules) - included))
        self.assertEqual(10, len(frameworks))
        self.assertIn("KMPFaceLinkInteract", frameworks)

    def test_cli_create_then_verify(self):
        out = self.dir / "release-manifest.json"
        args = [
            "create", "--source-sha", SOURCE_SHA, "--version", VERSION, "--zips-dir", str(self.zips),
            "--build-gradle", str(self.dir / "build.gradle.kts"),
            "--settings", str(self.dir / "settings.gradle.kts"),
            "--workflow", str(self.dir / "publish.yml"),
            "--out", str(out),
        ]
        (self.dir / "build.gradle.kts").write_text('val publishableModules = setOf(\n    "kmp-facelink",\n    "kmp-facelink-avatar",\n)\n')
        (self.dir / "settings.gradle.kts").write_text('include(":kmp-facelink")\ninclude(":kmp-facelink-avatar")\n')
        (self.dir / "publish.yml").write_text(
            "      matrix:\n        module:\n          - name: kmp-facelink\n            framework: KMPFaceLink\n"
            "          - name: kmp-facelink-avatar\n            framework: KMPFaceLinkAvatar\n"
        )

        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, rm.main(args))
            self.assertEqual(0, rm.main([
                "verify", "--manifest", str(out), "--zips-dir", str(self.zips),
                "--source-sha", SOURCE_SHA, "--version", VERSION,
            ]))
        self.assertEqual(GOLDEN.read_bytes(), out.read_bytes())

    def test_cli_rejects_module_missing_from_settings(self):
        (self.dir / "build.gradle.kts").write_text('val publishableModules = setOf("kmp-facelink", "kmp-gone")\n')
        (self.dir / "settings.gradle.kts").write_text('include(":kmp-facelink")\n')
        (self.dir / "publish.yml").write_text("            framework: KMPFaceLink\n")

        with contextlib.redirect_stderr(io.StringIO()) as stderr:
            status = rm.main([
                "create", "--source-sha", SOURCE_SHA, "--version", VERSION, "--zips-dir", str(self.zips),
                "--build-gradle", str(self.dir / "build.gradle.kts"),
                "--settings", str(self.dir / "settings.gradle.kts"),
                "--workflow", str(self.dir / "publish.yml"),
                "--out", str(self.dir / "m.json"),
            ])

        self.assertEqual(1, status)
        self.assertIn("kmp-gone", stderr.getvalue())


class VerifyTest(Workspace):
    def test_verifies_canonical_manifest_and_zips(self):
        manifest = rm.load_manifest(self.write_manifest(self.manifest()))

        rm.verify_zips(manifest, self.zips)
        rm.verify_identity(manifest, SOURCE_SHA, VERSION)

    def test_corrupted_zip_fails(self):
        manifest = self.manifest()
        (self.zips / "KMPFaceLink.xcframework.zip").write_bytes(b"KMPFaceLink synthetic fixture bytez\n")

        with self.assertRaisesRegex(rm.ManifestError, "KMPFaceLink: sha256"):
            rm.verify_zips(manifest, self.zips)

    def test_truncated_zip_fails(self):
        manifest = self.manifest()
        (self.zips / "KMPFaceLinkAvatar.xcframework.zip").write_bytes(b"KMPFaceLinkAvatar")

        with self.assertRaisesRegex(rm.ManifestError, "KMPFaceLinkAvatar: size"):
            rm.verify_zips(manifest, self.zips)

    def test_missing_and_extra_zips_fail(self):
        manifest = self.manifest()
        (self.zips / "KMPFaceLinkAvatar.xcframework.zip").unlink()
        with self.assertRaisesRegex(rm.ManifestError, "missing"):
            rm.verify_zips(manifest, self.zips)

        (self.zips / "KMPFaceLinkAvatar.xcframework.zip").write_bytes(fixture_bytes("KMPFaceLinkAvatar"))
        (self.zips / "Other.xcframework.zip").write_bytes(b"x")
        with self.assertRaisesRegex(rm.ManifestError, "not in manifest"):
            rm.verify_zips(manifest, self.zips)

    def test_wrong_source_or_version_fails(self):
        manifest = self.manifest()

        with self.assertRaisesRegex(rm.ManifestError, "source_sha"):
            rm.verify_identity(manifest, "2" * 40, None)
        with self.assertRaisesRegex(rm.ManifestError, "version"):
            rm.verify_identity(manifest, None, "0.3.1")

    def test_non_canonical_manifest_fails(self):
        path = self.dir / "release-manifest.json"
        path.write_text(json.dumps(self.manifest(), sort_keys=True))

        with self.assertRaisesRegex(rm.ManifestError, "canonical"):
            rm.load_manifest(path)

    def test_corrupted_manifests_fail(self):
        def mutate(change):
            manifest = copy.deepcopy(self.manifest())
            change(manifest)
            return manifest

        cases = {
            "unsupported schema_version": lambda m: m.update(schema_version=2),
            "unknown schema": lambda m: m.update(schema="other"),
            "manifest keys differ": lambda m: m.update(extra=True),
            "source_sha": lambda m: m.update(source_sha="abc"),
            "tag does not match": lambda m: m.update(tag="v9.9.9"),
            "MAJOR.MINOR.PATCH": lambda m: m.update(version="latest", tag="vlatest"),
            "duplicate module": lambda m: m.update(maven_modules=["kmp-facelink", "kmp-facelink"]),
            "not sorted": lambda m: m.update(maven_modules=["kmp-facelink-avatar", "kmp-facelink"]),
            "non-empty list": lambda m: m.update(xcframeworks=[]),
            "duplicate XCFramework": lambda m: m["xcframeworks"].append(dict(m["xcframeworks"][1])),
            "missing or invalid sha256": lambda m: m["xcframeworks"][0].update(sha256=""),
            "positive integer": lambda m: m["xcframeworks"][0].update(size=True),
            "file must be": lambda m: m["xcframeworks"][0].update(file="other.zip"),
            "unexpected keys": lambda m: m["xcframeworks"][0].pop("sha256"),
        }
        for message, change in cases.items():
            with self.subTest(message=message):
                with self.assertRaisesRegex(rm.ManifestError, message):
                    rm.load_manifest(self.write_manifest(mutate(change)))

    def test_bool_schema_version_is_rejected(self):
        manifest = self.manifest()
        manifest["schema_version"] = True

        with self.assertRaisesRegex(rm.ManifestError, "unsupported schema_version"):
            rm.validate(manifest)


class ReleaseTest(Workspace):
    def test_accepts_complete_draft_release(self):
        manifest = self.manifest()

        rm.verify_release(manifest, release_json(manifest), expect_draft=True)

    def test_published_state_must_match_expectation(self):
        manifest = self.manifest()

        rm.verify_release(manifest, release_json(manifest, draft=False), expect_draft=False)
        with self.assertRaisesRegex(rm.ManifestError, "draft"):
            rm.verify_release(manifest, release_json(manifest, draft=False), expect_draft=True)

    def test_release_mismatches_fail(self):
        manifest = self.manifest()

        def mutate(change):
            release = release_json(manifest)
            change(release)
            return release

        cases = {
            "release tag": lambda r: r.update(tag_name="v0.0.1"),
            "found 0": lambda r: r["assets"].pop(0),
            "found 2": lambda r: r["assets"].append(dict(r["assets"][0])),
            "interrupted upload": lambda r: r["assets"][0].update(state="starter"),
            "asset size": lambda r: r["assets"][0].update(size=1),
            "digest": lambda r: r["assets"][1].update(digest="sha256:" + "f" * 64),
            "digest None": lambda r: r["assets"][1].pop("digest"),
            "not in manifest": lambda r: r["assets"].append({"name": "Extra.xcframework.zip"}),
        }
        for message, change in cases.items():
            with self.subTest(message=message):
                with self.assertRaisesRegex(rm.ManifestError, message):
                    rm.verify_release(manifest, mutate(change), expect_draft=True)


class PackageSwiftTest(Workspace):
    def generate(self, manifest, release):
        release_path = self.dir / "release.json"
        release_path.write_text(json.dumps(release))
        out = self.dir / "Package.swift"
        subprocess.run(
            [sys.executable, str(GENERATOR), str(out), VERSION, str(release_path), str(self.zips)],
            check=True,
            capture_output=True,
        )
        return out.read_text()

    def test_generated_package_swift_matches_manifest_and_release(self):
        manifest = self.manifest()
        release = release_json(manifest)

        rm.verify_package_swift(manifest, self.generate(manifest, release), release)

    def test_tampered_checksum_fails(self):
        manifest = self.manifest()
        text = self.generate(manifest, release_json(manifest))
        text = text.replace(manifest["xcframeworks"][0]["sha256"], "0" * 64)

        with self.assertRaisesRegex(rm.ManifestError, "checksum"):
            rm.verify_package_swift(manifest, text)

    def test_url_of_another_release_fails(self):
        manifest = self.manifest()
        release = release_json(manifest)
        text = self.generate(manifest, release).replace("/assets/1000.zip", "/assets/999.zip")

        with self.assertRaisesRegex(rm.ManifestError, "not this release's asset"):
            rm.verify_package_swift(manifest, text, release)

    def test_version_and_target_mismatches_fail(self):
        manifest = self.manifest()
        text = self.generate(manifest, release_json(manifest))

        with self.assertRaisesRegex(rm.ManifestError, "version"):
            rm.verify_package_swift(manifest, text.replace(VERSION, "0.3.1"))
        (self.zips / "KMPFaceLinkAvatar.xcframework.zip").unlink()
        partial = self.generate(manifest, release_json(manifest))
        with self.assertRaisesRegex(rm.ManifestError, "binary targets"):
            rm.verify_package_swift(manifest, partial)


class MetadataCommitTest(Workspace):
    def git(self, *args):
        return subprocess.run(
            ["git", "-C", str(self.repo), *args], check=True, capture_output=True, text=True
        ).stdout.strip()

    def setUp(self):
        super().setUp()
        self.repo = self.dir / "repo"
        self.repo.mkdir()
        self.git("init", "-q")
        self.git("config", "user.email", "test@example.invalid")
        self.git("config", "user.name", "test")
        self.git("config", "commit.gpgsign", "false")
        (self.repo / "Package.swift").write_text("// old\n")
        (self.repo / "Source.kt").write_text("fun a() = 1\n")
        self.git("add", ".")
        self.git("commit", "-q", "-m", "source")
        self.source = self.git("rev-parse", "HEAD")
        manifest = rm.create_manifest(self.source, VERSION, self.zips, MODULES, FRAMEWORKS)
        self.manifest = manifest
        self.package_swift = PackageSwiftTest.generate(self, manifest, release_json(manifest))

    def commit(self, files, message="Update Package.swift for v0.3.202612120000 [skip ci]"):
        for name, text in files.items():
            (self.repo / name).write_text(text)
        self.git("add", ".")
        self.git("commit", "-q", "-m", message)
        return self.git("rev-parse", "HEAD")

    def test_accepts_child_commit_that_changes_only_package_swift(self):
        metadata = self.commit({"Package.swift": self.package_swift})

        rm.verify_metadata_commit(self.manifest, self.repo, metadata)

    def test_rejects_metadata_commit_with_other_changes(self):
        metadata = self.commit({"Package.swift": self.package_swift, "Source.kt": "fun a() = 2\n"})

        with self.assertRaisesRegex(rm.ManifestError, "expected only Package.swift"):
            rm.verify_metadata_commit(self.manifest, self.repo, metadata)

    def test_rejects_metadata_commit_on_top_of_moved_source(self):
        self.commit({"Source.kt": "fun a() = 3\n"}, message="later merge")
        metadata = self.commit({"Package.swift": self.package_swift})

        with self.assertRaisesRegex(rm.ManifestError, "source commit"):
            rm.verify_metadata_commit(self.manifest, self.repo, metadata)

    def test_rejects_package_swift_that_does_not_match_manifest(self):
        metadata = self.commit({"Package.swift": self.package_swift.replace(VERSION, "0.3.1")})

        with self.assertRaisesRegex(rm.ManifestError, "version"):
            rm.verify_metadata_commit(self.manifest, self.repo, metadata)

    def test_rejects_unknown_commit(self):
        with self.assertRaisesRegex(rm.ManifestError, "git rev-list"):
            rm.verify_metadata_commit(self.manifest, self.repo, "2" * 40)


if __name__ == "__main__":
    unittest.main()
