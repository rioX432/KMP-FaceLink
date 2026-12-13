#!/usr/bin/env python3
"""Create and verify the release-candidate manifest that binds a release to exact bytes.

The manifest records the gated source commit, the version and tag, the Maven module inventory
and the SHA-256 and size of every XCFramework zip. It is serialized canonically (sorted keys,
fixed indentation, trailing newline) so the same inputs always produce the same bytes and any
edit is detected.

Subcommands:
  create                 write the manifest for a directory of XCFramework zips
  verify                 check the manifest's schema/canonical form and the zips' bytes
  verify-release         check a GitHub release JSON's assets against the manifest
  verify-package-swift   check Package.swift's binary targets against the manifest
  verify-metadata-commit check that the tagged release-metadata commit is the source commit
                         plus a Package.swift change and nothing else
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

SCHEMA = "kmp-facelink.release-manifest"
SCHEMA_VERSION = 1
ZIP_SUFFIX = ".xcframework.zip"
METADATA_FILES = ("Package.swift",)
TOP_LEVEL_KEYS = {"schema", "schema_version", "source_sha", "version", "tag", "maven_modules", "xcframeworks"}
FRAMEWORK_KEYS = {"name", "file", "sha256", "size"}

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")
VERSION_PATTERN = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
FRAMEWORK_PATTERN = re.compile(r"^[A-Za-z][A-Za-z0-9]*$")
MODULE_PATTERN = re.compile(r"^[a-z][a-z0-9-]*$")
BINARY_TARGET = re.compile(
    r'\.binaryTarget\(\s*name:\s*"([^"]+)",\s*url:\s*"([^"]+)",\s*checksum:\s*"([^"]+)"\s*\)'
)
SWIFT_VERSION = re.compile(r'^let version = "([^"]+)"$', re.MULTILINE)


class ManifestError(Exception):
    """The manifest, or what it is checked against, does not match."""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def canonical_bytes(manifest: dict) -> bytes:
    return (json.dumps(manifest, sort_keys=True, indent=2, ensure_ascii=True) + "\n").encode("ascii")


def manifest_digest(manifest: dict) -> str:
    return hashlib.sha256(canonical_bytes(manifest)).hexdigest()


def publishable_modules(build_gradle: str) -> list[str]:
    """Read `val publishableModules = setOf(...)` from the root build.gradle.kts."""
    match = re.search(r"val publishableModules\s*=\s*setOf\((.*?)\)", build_gradle, re.DOTALL)
    if match is None:
        raise ManifestError("build.gradle.kts does not declare publishableModules")
    modules = re.findall(r'"([^"]+)"', match.group(1))
    if not modules:
        raise ManifestError("publishableModules is empty")
    if len(set(modules)) != len(modules):
        raise ManifestError("publishableModules lists a module twice")
    return sorted(modules)


def included_projects(settings: str) -> set[str]:
    return set(re.findall(r'include\(\s*":([^"]+)"\s*\)', settings))


def expected_frameworks(workflow: str) -> list[str]:
    """Read the XCFramework names from the publish workflow's build matrix (`framework: X`)."""
    names = re.findall(r"^\s+framework:\s*([A-Za-z][A-Za-z0-9]*)\s*$", workflow, re.MULTILINE)
    if not names:
        raise ManifestError("publish workflow declares no XCFramework matrix entries")
    if len(set(names)) != len(names):
        raise ManifestError("publish workflow lists an XCFramework twice")
    return sorted(names)


def zip_files(zips_dir: Path) -> dict[str, Path]:
    if not zips_dir.is_dir():
        raise ManifestError(f"{zips_dir} is not a directory")
    return {path.name[: -len(ZIP_SUFFIX)]: path for path in zips_dir.glob(f"*{ZIP_SUFFIX}")}


def create_manifest(
    source_sha: str,
    version: str,
    zips_dir: Path,
    modules: list[str],
    frameworks: list[str],
) -> dict:
    present = zip_files(zips_dir)
    missing = sorted(set(frameworks) - set(present))
    extra = sorted(set(present) - set(frameworks))
    if missing:
        raise ManifestError("missing XCFramework zip(s): " + ", ".join(missing))
    if extra:
        raise ManifestError("unexpected XCFramework zip(s): " + ", ".join(extra))
    manifest = {
        "schema": SCHEMA,
        "schema_version": SCHEMA_VERSION,
        "source_sha": source_sha,
        "version": version,
        "tag": f"v{version}",
        "maven_modules": sorted(modules),
        "xcframeworks": [
            {
                "name": name,
                "file": present[name].name,
                "sha256": sha256_file(present[name]),
                "size": present[name].stat().st_size,
            }
            for name in sorted(frameworks)
        ],
    }
    validate(manifest)
    return manifest


def validate(manifest: object) -> None:
    """Schema checks that do not need the zips."""
    if not isinstance(manifest, dict):
        raise ManifestError("manifest is not a JSON object")
    if manifest.get("schema") != SCHEMA:
        raise ManifestError(f"unknown schema {manifest.get('schema')!r}")
    version_field = manifest.get("schema_version")
    if isinstance(version_field, bool) or version_field != SCHEMA_VERSION:
        raise ManifestError(f"unsupported schema_version {manifest.get('schema_version')!r}")
    keys = set(manifest)
    if keys != TOP_LEVEL_KEYS:
        raise ManifestError(
            f"manifest keys differ: missing {sorted(TOP_LEVEL_KEYS - keys)}, unknown {sorted(keys - TOP_LEVEL_KEYS)}"
        )
    if not isinstance(manifest["source_sha"], str) or not SHA_PATTERN.match(manifest["source_sha"]):
        raise ManifestError("source_sha is not a full lowercase commit SHA")
    if not isinstance(manifest["version"], str) or not VERSION_PATTERN.match(manifest["version"]):
        raise ManifestError("version is not MAJOR.MINOR.PATCH")
    if manifest["tag"] != f"v{manifest['version']}":
        raise ManifestError("tag does not match version")

    modules = manifest["maven_modules"]
    if not isinstance(modules, list) or not modules:
        raise ManifestError("maven_modules must be a non-empty list")
    if not all(isinstance(m, str) and MODULE_PATTERN.match(m) for m in modules):
        raise ManifestError("maven_modules contains an invalid module name")
    if len(set(modules)) != len(modules):
        raise ManifestError("duplicate module in maven_modules")
    if modules != sorted(modules):
        raise ManifestError("maven_modules is not sorted")

    frameworks = manifest["xcframeworks"]
    if not isinstance(frameworks, list) or not frameworks:
        raise ManifestError("xcframeworks must be a non-empty list")
    names = []
    for entry in frameworks:
        if not isinstance(entry, dict) or set(entry) != FRAMEWORK_KEYS:
            raise ManifestError(f"xcframework entry has unexpected keys: {entry!r}")
        name = entry["name"]
        if not isinstance(name, str) or not FRAMEWORK_PATTERN.match(name):
            raise ManifestError(f"invalid XCFramework name {name!r}")
        if entry["file"] != f"{name}{ZIP_SUFFIX}":
            raise ManifestError(f"{name}: file must be {name}{ZIP_SUFFIX}")
        if not isinstance(entry["sha256"], str) or not SHA256_PATTERN.match(entry["sha256"]):
            raise ManifestError(f"{name}: missing or invalid sha256")
        if not isinstance(entry["size"], int) or isinstance(entry["size"], bool) or entry["size"] <= 0:
            raise ManifestError(f"{name}: size must be a positive integer")
        names.append(name)
    if len(set(names)) != len(names):
        raise ManifestError("duplicate XCFramework in xcframeworks")
    if names != sorted(names):
        raise ManifestError("xcframeworks is not sorted by name")


def load_manifest(path: Path) -> dict:
    raw = path.read_bytes()
    try:
        manifest = json.loads(raw.decode("ascii"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ManifestError(f"{path}: not canonical ASCII JSON ({error})") from error
    validate(manifest)
    if raw != canonical_bytes(manifest):
        raise ManifestError(f"{path}: not in canonical form")
    return manifest


def verify_zips(manifest: dict, zips_dir: Path) -> None:
    present = zip_files(zips_dir)
    listed = {entry["name"]: entry for entry in manifest["xcframeworks"]}
    missing = sorted(set(listed) - set(present))
    extra = sorted(set(present) - set(listed))
    if missing:
        raise ManifestError("missing XCFramework zip(s): " + ", ".join(missing))
    if extra:
        raise ManifestError("XCFramework zip(s) not in manifest: " + ", ".join(extra))
    for name, entry in sorted(listed.items()):
        path = present[name]
        if path.stat().st_size != entry["size"]:
            raise ManifestError(f"{name}: size {path.stat().st_size} != manifest {entry['size']}")
        actual = sha256_file(path)
        if actual != entry["sha256"]:
            raise ManifestError(f"{name}: sha256 {actual} != manifest {entry['sha256']}")


def verify_identity(manifest: dict, source_sha: str | None, version: str | None) -> None:
    if source_sha is not None and manifest["source_sha"] != source_sha:
        raise ManifestError(f"source_sha {manifest['source_sha']} != expected {source_sha}")
    if version is not None and manifest["version"] != version:
        raise ManifestError(f"version {manifest['version']} != expected {version}")


def verify_release(manifest: dict, release: dict, expect_draft: bool | None) -> None:
    """Check that the release carries exactly the manifest's zips, fully uploaded, byte-identical."""
    if release.get("tag_name") != manifest["tag"]:
        raise ManifestError(f"release tag {release.get('tag_name')!r} != manifest {manifest['tag']!r}")
    if expect_draft is not None and release.get("draft") is not expect_draft:
        raise ManifestError(f"release draft={release.get('draft')!r}, expected {expect_draft}")
    assets: dict[str, list[dict]] = {}
    for asset in release.get("assets", []):
        assets.setdefault(asset.get("name"), []).append(asset)
    listed = {entry["file"]: entry for entry in manifest["xcframeworks"]}
    extra = sorted(n for n in assets if n and n.endswith(ZIP_SUFFIX) and n not in listed)
    if extra:
        raise ManifestError("release has XCFramework asset(s) not in manifest: " + ", ".join(extra))
    for file_name, entry in sorted(listed.items()):
        matches = assets.get(file_name, [])
        if len(matches) != 1:
            raise ManifestError(f"{file_name}: expected one release asset, found {len(matches)}")
        asset = matches[0]
        if asset.get("state") != "uploaded":
            raise ManifestError(f"{file_name}: asset state {asset.get('state')!r} (interrupted upload?)")
        if asset.get("size") != entry["size"]:
            raise ManifestError(f"{file_name}: asset size {asset.get('size')} != manifest {entry['size']}")
        if asset.get("digest") != f"sha256:{entry['sha256']}":
            raise ManifestError(f"{file_name}: asset digest {asset.get('digest')!r} != manifest sha256")


def verify_package_swift(manifest: dict, package_swift: str, release: dict | None = None) -> None:
    versions = SWIFT_VERSION.findall(package_swift)
    if versions != [manifest["version"]]:
        raise ManifestError(f"Package.swift version {versions} != manifest {manifest['version']}")
    targets = BINARY_TARGET.findall(package_swift)
    names = [name for name, _, _ in targets]
    if len(set(names)) != len(names):
        raise ManifestError("Package.swift declares a binary target twice")
    listed = {entry["name"]: entry for entry in manifest["xcframeworks"]}
    if set(names) != set(listed):
        raise ManifestError(
            f"Package.swift binary targets {sorted(names)} != manifest {sorted(listed)}"
        )
    asset_urls = {}
    if release is not None:
        asset_urls = {asset.get("name"): asset.get("url") for asset in release.get("assets", [])}
    for name, url, checksum in targets:
        if checksum != listed[name]["sha256"]:
            raise ManifestError(f"{name}: Package.swift checksum {checksum} != manifest sha256")
        if release is not None and url != f"{asset_urls.get(listed[name]['file'])}.zip":
            raise ManifestError(f"{name}: Package.swift URL {url} is not this release's asset")


def _git(repo: Path, *args: str) -> str:
    result = subprocess.run(
        ["git", "-C", str(repo), *args], check=False, capture_output=True, text=True
    )
    if result.returncode != 0:
        raise ManifestError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def verify_metadata_commit(manifest: dict, repo: Path, metadata_sha: str) -> None:
    """The tagged commit must be a direct child of source_sha that changes only Package.swift."""
    if not SHA_PATTERN.match(metadata_sha):
        raise ManifestError(f"not a full lowercase commit SHA: {metadata_sha!r}")
    parents = _git(repo, "rev-list", "--parents", "-n", "1", metadata_sha).split()
    if parents[1:] != [manifest["source_sha"]]:
        raise ManifestError(
            f"{metadata_sha} parents {parents[1:]} != [{manifest['source_sha']}] (source commit)"
        )
    changed = _git(repo, "diff", "--name-only", "--no-renames", manifest["source_sha"], metadata_sha).split()
    if changed != list(METADATA_FILES):
        raise ManifestError(f"release-metadata commit changes {changed}, expected only Package.swift")
    verify_package_swift(manifest, _git(repo, "show", f"{metadata_sha}:Package.swift"))


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    create = sub.add_parser("create")
    create.add_argument("--source-sha", required=True)
    create.add_argument("--version", required=True)
    create.add_argument("--zips-dir", type=Path, required=True)
    create.add_argument("--build-gradle", type=Path, default=Path("build.gradle.kts"))
    create.add_argument("--settings", type=Path, default=Path("settings.gradle.kts"))
    create.add_argument(
        "--workflow", type=Path, default=Path(".github/workflows/publish-github-packages.yml")
    )
    create.add_argument("--out", type=Path, required=True)

    verify = sub.add_parser("verify")
    verify.add_argument("--manifest", type=Path, required=True)
    verify.add_argument("--zips-dir", type=Path, required=True)
    verify.add_argument("--source-sha")
    verify.add_argument("--version")

    release = sub.add_parser("verify-release")
    release.add_argument("--manifest", type=Path, required=True)
    release.add_argument("--release-json", type=Path, required=True)
    draft = release.add_mutually_exclusive_group()
    draft.add_argument("--expect-draft", dest="expect_draft", action="store_const", const=True)
    draft.add_argument("--expect-published", dest="expect_draft", action="store_const", const=False)

    package = sub.add_parser("verify-package-swift")
    package.add_argument("--manifest", type=Path, required=True)
    package.add_argument("--package-swift", type=Path, required=True)
    package.add_argument("--release-json", type=Path)

    commit = sub.add_parser("verify-metadata-commit")
    commit.add_argument("--manifest", type=Path, required=True)
    commit.add_argument("--metadata-sha", required=True)
    commit.add_argument("--repo", type=Path, default=Path("."))
    return parser.parse_args(argv)


def run(args: argparse.Namespace) -> str:
    if args.command == "create":
        modules = publishable_modules(args.build_gradle.read_text(encoding="utf-8"))
        unknown = sorted(set(modules) - included_projects(args.settings.read_text(encoding="utf-8")))
        if unknown:
            raise ManifestError("publishable module(s) not included in settings: " + ", ".join(unknown))
        frameworks = expected_frameworks(args.workflow.read_text(encoding="utf-8"))
        manifest = create_manifest(args.source_sha, args.version, args.zips_dir, modules, frameworks)
        args.out.write_bytes(canonical_bytes(manifest))
        return f"wrote {args.out} (sha256 {manifest_digest(manifest)})"

    manifest = load_manifest(args.manifest)
    if args.command == "verify":
        verify_identity(manifest, args.source_sha, args.version)
        verify_zips(manifest, args.zips_dir)
    elif args.command == "verify-release":
        verify_release(manifest, json.loads(args.release_json.read_text(encoding="utf-8")), args.expect_draft)
    elif args.command == "verify-package-swift":
        release = json.loads(args.release_json.read_text(encoding="utf-8")) if args.release_json else None
        verify_package_swift(manifest, args.package_swift.read_text(encoding="utf-8"), release)
    elif args.command == "verify-metadata-commit":
        verify_metadata_commit(manifest, args.repo, args.metadata_sha)
    return f"{args.command}: OK ({args.manifest}, sha256 {manifest_digest(manifest)})"


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        print(run(args))
    except (ManifestError, OSError, json.JSONDecodeError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
