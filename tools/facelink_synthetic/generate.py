"""Generate a synthetic RGB-D fixture from a recipe, validate it, and optionally compare it with a
committed manifest. One command, from the repository root:

    python3 -m tools.facelink_synthetic.generate \
        --recipe tools/facelink_synthetic/recipes/procedural-smoke-v1.json \
        --output build/synthetic-fixtures/procedural-smoke-v1 \
        --expect-manifest tools/facelink_synthetic/fixtures/procedural-smoke-v1.manifest.json

Exit codes: 0 PASS, 1 FAIL (validation, requested motion or manifest mismatch), 2 invalid or
unsupported recipe, 3 BLOCKED (the backend cannot run here; never reported as success).

The output folder must not exist yet. Files are written to a temporary sibling folder, validated,
and only then renamed into place, so a failed or interrupted run leaves no half-written fixture.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
import tempfile
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_synthetic import blender_backend, procedural_backend  # noqa: E402
from tools.facelink_synthetic.recipe import (  # noqa: E402
    BLENDER_BACKEND,
    HARD_MAX_TOTAL_BYTES,
    validate_recipe,
)
from tools.facelink_synthetic.sequence_contract import SyntheticFixtureError, load_json  # noqa: E402
from tools.facelink_synthetic.validate_sequence import validate_fixture  # noqa: E402

EXIT_PASS = 0
EXIT_FAIL = 1
EXIT_INVALID = 2
EXIT_BLOCKED = 3
FIXTURE_DIRECTORY_MODE = 0o755
INVALID_CHECKS = frozenset(("schema", "recipe", "unsupported", "storage"))


def build_files(recipe: Mapping[str, Any], recipe_directory: Path) -> dict[str, bytes]:
    """Validate the recipe, enforce the storage bound and run its backend in memory."""
    validate_recipe(recipe)
    if recipe["backend"] == BLENDER_BACKEND:
        return blender_backend.run(recipe, recipe_directory)
    limit = min(recipe["storage"]["max_total_bytes"], HARD_MAX_TOTAL_BYTES)
    if procedural_backend.estimated_bytes(recipe) > limit:
        raise SyntheticFixtureError("storage", f"the fixture would exceed its {limit}-byte storage bound")
    files = procedural_backend.generate(recipe)
    if sum(len(data) for data in files.values()) > limit:
        raise SyntheticFixtureError("storage", f"the fixture exceeds its {limit}-byte storage bound")
    return files


def write_fixture(recipe_path: Path, output: Path, expect_manifest: Path | None = None) -> dict[str, Any]:
    """Generate, validate and atomically place a fixture. Raises on any failure, leaving no output."""
    if output.exists():
        raise SyntheticFixtureError("storage", f"{output} already exists; remove it or choose a new folder")
    recipe = load_json(recipe_path.read_bytes(), "recipe")
    files = build_files(recipe, recipe_path.parent)
    output.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{output.name}.", dir=output.parent))
    try:
        staging.chmod(FIXTURE_DIRECTORY_MODE)  # mkdtemp creates 0700; a fixture is ordinary data.
        for name, data in files.items():
            (staging / name).write_bytes(data)
        report = validate_fixture(staging, recipe)
        if expect_manifest is not None and expect_manifest.read_bytes() != files["manifest.json"]:
            raise SyntheticFixtureError("hash", f"generated manifest differs from {expect_manifest}")
        os.replace(staging, output)
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise
    return {"status": "PASS", "output": str(output), "bytes": sum(map(len, files.values())), **report.__dict__}


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--recipe", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="new folder for the fixture")
    parser.add_argument("--expect-manifest", type=Path, help="committed manifest the output must equal byte for byte")
    args = parser.parse_args(argv)
    try:
        result = write_fixture(args.recipe, args.output, args.expect_manifest)
    except blender_backend.GenerationBlocked as blocked:
        print(json.dumps({"status": "BLOCKED", "reason": str(blocked)}))
        return EXIT_BLOCKED
    except SyntheticFixtureError as error:
        print(json.dumps({"status": "FAIL", "check": error.check, "reason": error.reason}))
        return EXIT_INVALID if error.check in INVALID_CHECKS else EXIT_FAIL
    print(json.dumps(result, sort_keys=True))
    return EXIT_PASS


if __name__ == "__main__":
    sys.exit(main())
