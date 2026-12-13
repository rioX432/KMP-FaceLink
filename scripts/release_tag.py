#!/usr/bin/env python3
"""Derive the release version from the ref that started the publish workflow.

Releases are requested by pushing a release-request tag `release/v<MAJOR>.<MINOR>.<PATCH>` on a
commit of the release branch. The workflow then publishes version `<MAJOR>.<MINOR>.<PATCH>` and
creates the SwiftPM version tag `v<MAJOR>.<MINOR>.<PATCH>` on a release-metadata commit (the
requested commit plus a regenerated Package.swift).

Why two tags: SwiftPM reads Package.swift from the tree of the version tag it resolves
(`v1.2.3` and `1.2.3` both parse as versions), and Package.swift must carry the XCFramework URLs
and checksums of that very release, which exist only after the binaries were built from the
requested commit. A tag cannot be moved without force, so the version tag is created once, by the
workflow, on the commit that carries the right Package.swift. `release/v1.2.3` does not parse as a
version for SwiftPM, so consumers never resolve the requested commit's stale Package.swift.

Subcommands:
  resolve       print (and write to GITHUB_OUTPUT) the version, version tag and mode for a run
  should-mirror decide whether a release's Package.swift may replace the release branch's copy
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path

RELEASE_TAG_PREFIX = "release/v"
VERSION_TAG_PREFIX = "v"
DEFAULT_BRANCH = "master"
_NUMBER = r"(?:0|[1-9][0-9]*)"
VERSION_PATTERN = re.compile(rf"^{_NUMBER}\.{_NUMBER}\.{_NUMBER}$")
RELEASE_TAG_REF = re.compile(rf"^refs/tags/release/v({_NUMBER}\.{_NUMBER}\.{_NUMBER})$")
SWIFT_VERSION = re.compile(r'^let version = "([^"]+)"$', re.MULTILINE)


class ReleaseTagError(Exception):
    """The ref or version cannot be released."""


def is_release_tag_ref(ref: str) -> bool:
    return RELEASE_TAG_REF.match(ref) is not None


def version_from_ref(ref: str) -> str:
    """Return `1.2.3` for `refs/tags/release/v1.2.3`; reject anything else."""
    match = RELEASE_TAG_REF.match(ref)
    if match is None:
        raise ReleaseTagError(
            f"{ref!r} is not a release-request tag ref (refs/tags/{RELEASE_TAG_PREFIX}MAJOR.MINOR.PATCH, "
            "numbers without leading zeros)"
        )
    return match.group(1)


def validate_version(version: str) -> str:
    if not VERSION_PATTERN.match(version):
        raise ReleaseTagError(f"version {version!r} is not MAJOR.MINOR.PATCH without leading zeros")
    return version


def version_key(version: str) -> tuple[int, int, int]:
    major, minor, patch = (int(part) for part in validate_version(version).split("."))
    return major, minor, patch


def resolve(ref: str, dry_run: bool, input_version: str, default_version: str, branch: str = DEFAULT_BRANCH) -> dict:
    """Decide what a run publishes.

    * A release-request tag ref publishes the tag's version (an explicit `version` input must
      match it). This is the only way to publish.
    * The release branch itself is accepted only for a dry run (rehearsal); its version is the
      `version` input, else `default_version` (VERSION_NAME from gradle.properties).
    """
    if is_release_tag_ref(ref):
        version = version_from_ref(ref)
        if input_version and input_version != version:
            raise ReleaseTagError(f"version input {input_version!r} does not match tag version {version!r}")
        mode = "rehearsal" if dry_run else "release"
    elif ref == f"refs/heads/{branch}":
        if not dry_run:
            raise ReleaseTagError(
                f"publishing from {ref} is not allowed; push a {RELEASE_TAG_PREFIX}<version> tag "
                "(or dispatch from one), or set dry_run for a rehearsal"
            )
        version = validate_version(input_version or default_version)
        mode = "rehearsal"
    else:
        raise ReleaseTagError(
            f"{ref!r} is neither a {RELEASE_TAG_PREFIX}<version> tag nor refs/heads/{branch}"
        )
    return {"version": version, "tag": f"{VERSION_TAG_PREFIX}{version}", "mode": mode}


def swift_package_version(package_swift: str) -> str | None:
    versions = SWIFT_VERSION.findall(package_swift)
    if len(versions) != 1:
        return None
    return versions[0] if VERSION_PATTERN.match(versions[0]) else None


def should_mirror(version: str, branch_package_swift: str) -> tuple[bool, str]:
    """Mirror only a strictly newer release, so a patch on an older line never regresses the branch."""
    current = swift_package_version(branch_package_swift)
    if current is None:
        return True, "the branch's Package.swift has no readable version; mirroring"
    if version_key(version) > version_key(current):
        return True, f"{version} is newer than the branch's {current}"
    return False, f"{version} is not newer than the branch's {current}; leaving the branch unchanged"


def _bool(value: str) -> bool:
    lowered = value.strip().lower()
    if lowered in ("true", "1"):
        return True
    if lowered in ("false", "0", ""):
        return False
    raise argparse.ArgumentTypeError(f"not a boolean: {value!r}")


def default_version_from_gradle(path: Path) -> str:
    match = re.search(r"^VERSION_NAME=\s*(\S+)\s*$", path.read_text(encoding="utf-8"), re.MULTILINE)
    if match is None:
        raise ReleaseTagError(f"{path} does not declare VERSION_NAME")
    return match.group(1)


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    res = sub.add_parser("resolve")
    res.add_argument("--ref", required=True, help="the triggering ref (GITHUB_REF)")
    res.add_argument("--dry-run", type=_bool, default=False)
    res.add_argument("--version", default="", help="optional workflow_dispatch version input")
    res.add_argument("--branch", default=DEFAULT_BRANCH)
    res.add_argument("--gradle-properties", type=Path, default=Path("gradle.properties"))
    res.add_argument("--github-output", type=Path, default=os.environ.get("GITHUB_OUTPUT"))

    mirror = sub.add_parser("should-mirror")
    mirror.add_argument("--version", required=True)
    mirror.add_argument("--package-swift", type=Path, required=True, help="the branch's Package.swift")
    mirror.add_argument("--github-output", type=Path, default=os.environ.get("GITHUB_OUTPUT"))
    return parser.parse_args(argv)


def _write_outputs(path: Path | None, values: dict) -> None:
    if path is None:
        return
    with path.open("a", encoding="utf-8") as handle:
        for key, value in values.items():
            handle.write(f"{key}={value}\n")


def run(args: argparse.Namespace) -> str:
    if args.command == "resolve":
        default_version = ""
        if not is_release_tag_ref(args.ref) and not args.version:
            default_version = default_version_from_gradle(args.gradle_properties)
        result = resolve(args.ref, args.dry_run, args.version.strip(), default_version, args.branch)
        _write_outputs(args.github_output, result)
        return f"{result['mode']}: version {result['version']} (version tag {result['tag']}) from {args.ref}"
    mirror, reason = should_mirror(validate_version(args.version), args.package_swift.read_text(encoding="utf-8"))
    _write_outputs(args.github_output, {"mirror": "true" if mirror else "false"})
    return reason


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        print(run(args))
    except (ReleaseTagError, OSError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
