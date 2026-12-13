#!/usr/bin/env python3
"""One same-input replay invocation: real arms on identical inputs, compared, with a difference report (#1034).

Steps, each failing closed before the next:

1. Render the committed synthetic clip (`tools/facelink_conformance/fixtures/same_input/`) with its single
   pixel generator, require the committed manifest to match byte for byte, and verify every decoded frame hash.
2. Decoded-RGB lane: the Kotlin `sameInputReplay` Gradle task runs the production desktop estimator (JVM ONNX,
   IMAGE mode) as a raw arm, an independent rerun of the same configuration, and the production live EMA
   smoother (a real changed filter). The LIVE_STREAM lane is written as UNAVAILABLE, never substituted.
3. Observation lane: the raw estimates become a `facelink-observation-replay/1` input. The Rust
   `facelink-replay` binary and the Kotlin `experimentalReplay` task process it (BASELINE), and Rust also runs
   the legacy One Euro preset. `observation_arm_adapter.py` turns their actual output streams into arms.
4. `compare_arms.py` compares each pair under the frozen tolerances and writes a JSON and Markdown report.

Expected outcomes: identical arms reach PARITY_PASS, changed-filter arms DIFFERENCES_ATTRIBUTED (on the
corrected stage only), and the LIVE_STREAM comparison is REFUSED as NOT_RUN. No human clip is run here.

`<out>/summary.json` and `<out>/summary.md` list every comparison. Exit status: 0 every comparison matched its
expectation, 1 any did not, 2 setup or run failure.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Sequence

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from tools.facelink_conformance.same_input_contract import (  # noqa: E402
    SameInputContractError,
    check_frames_file,
    load_manifest_bytes,
)

MANIFEST = ROOT / "tools/facelink_conformance/fixtures/same_input/synthetic_cartoon_face_v1.manifest.json"
PROTOCOL = ROOT / "tools/facelink_evaluation/protocols/face-quality-protocol-v1.json"
RUST_DIR = ROOT / "rust"
ADAPTER = "tools.facelink_conformance.observation_arm_adapter"
SOURCE_ARM = "facelink-onnx-image"
SOURCE_STAGE = "raw"
# (baseline, candidate, expected outcome, expected attribution). A changed filter must differ on the corrected
# stage only: its raw estimates are the baseline's. The LIVE_STREAM refusal must be for unavailability (NOT_RUN).
COMPARISONS = (
    ("facelink-onnx-image", "facelink-onnx-image-rerun", "parity", []),
    ("facelink-onnx-image", "facelink-onnx-image-ema", "difference", ["CORRECTION"]),
    ("kotlin-baseline", "rust-baseline", "parity", []),
    ("rust-baseline", "rust-legacy-one-euro", "difference", ["CORRECTION"]),
    ("facelink-onnx-image", "facelink-live-stream", "refused", "UNAVAILABLE"),
)


class SetupError(Exception):
    pass


def run(command: Sequence[str], cwd: Path = ROOT) -> subprocess.CompletedProcess[str]:
    return subprocess.run(list(command), cwd=cwd, text=True, capture_output=True, check=False)


def checked(command: Sequence[str], label: str, cwd: Path = ROOT) -> None:
    result = run(command, cwd)
    if result.returncode != 0:
        raise SetupError(f"{label} failed:\n{(result.stdout + result.stderr).strip()[-3000:]}")


def gradle_path(path: Path) -> str:
    """Repository-relative when possible; the Gradle tasks resolve relative paths against the repository root."""
    try:
        return os.path.relpath(path, ROOT) if path.resolve().is_relative_to(ROOT) else str(path)
    except ValueError:
        return str(path)


def prepare_clip(out: Path) -> Path:
    frames = out / "frames.rgba"
    checked([sys.executable, "-m", "tools.facelink_conformance.synthetic_face_sequence",
             "--frames-out", str(frames), "--check", str(MANIFEST)], "synthetic generator")
    try:
        manifest = load_manifest_bytes(MANIFEST.read_bytes())
        check_frames_file(manifest, frames.read_bytes(), lambda data: hashlib.sha256(data).hexdigest())
    except SameInputContractError as error:
        raise SetupError(f"clip refused: {error}") from error
    return frames


def decoded_rgb_arms(args: argparse.Namespace, frames: Path, arms: Path, sha: str) -> None:
    checked([args.gradlew, "--quiet", args.same_input_task, f"-PsameInputManifest={gradle_path(MANIFEST)}",
             f"-PsameInputFrames={gradle_path(frames)}", f"-PsameInputOut={gradle_path(arms)}",
             f"-PsameInputSourceSha={sha}", "-PsameInputOverwrite=true"], "Kotlin sameInputReplay",
            args.gradle_project_dir)


def observation_arms(args: argparse.Namespace, out: Path, arms: Path, sha: str) -> None:
    source = arms / f"{SOURCE_ARM}.arm.jsonl"
    common = ["--manifest", str(MANIFEST), "--source-arm", str(source), "--stage", SOURCE_STAGE]
    checked(["cargo", "build", "--locked", "--release", "-p", "facelink-replay"], "cargo build", RUST_DIR)
    binary = RUST_DIR / "target/release/facelink-replay"
    runs = (("baseline", "rust"), ("baseline", "kotlin"), ("legacy-one-euro", "rust"))
    for preset in sorted({preset for preset, _ in runs}):
        checked([sys.executable, "-m", ADAPTER, "build-input", *common, "--preset", preset,
                 "--out", str(out / f"observations-{preset}.jsonl")], f"build {preset} observations")
    for preset, implementation in runs:
        source_input = out / f"observations-{preset}.jsonl"
        processed = out / f"observations-{preset}.{implementation}.jsonl"
        if implementation == "rust":
            checked([str(binary), "--overwrite", str(source_input), str(processed), sha], f"Rust {preset}")
        else:
            checked([args.gradlew, "--quiet", args.replay_task, f"-PreplayInput={gradle_path(source_input)}",
                     f"-PreplayOutput={processed}", f"-PreplaySourceSha={sha}", "-PreplayOverwrite=true"],
                    f"Kotlin experimentalReplay {preset}", args.gradle_project_dir)
        checked([sys.executable, "-m", ADAPTER, "convert", *common, "--observation-input", str(source_input),
                 "--processor-output", str(processed), "--arm-id", f"{implementation}-{preset}",
                 "--out", str(arms / f"{implementation}-{preset}.arm.jsonl")], f"convert {implementation} {preset}")


def compare_all(out: Path, arms: Path) -> list[dict[str, object]]:
    rows = []
    for baseline, candidate, expect, attribution in COMPARISONS:
        stem = out / f"{baseline}--{candidate}"
        result = run([sys.executable, "-m", "tools.facelink_conformance.compare_arms", "--manifest", str(MANIFEST),
                      "--baseline", str(arms / f"{baseline}.arm.jsonl"),
                      "--candidate", str(arms / f"{candidate}.arm.jsonl"), "--protocol", str(PROTOCOL),
                      "--expect", expect, "--report-out", f"{stem}.json", "--markdown-out", f"{stem}.md"])
        row: dict[str, object] = {"baseline": baseline, "candidate": candidate, "expect": expect,
                                  "report": f"{stem.name}.json"}
        if result.returncode == 2 or not Path(f"{stem}.json").is_file():
            row.update(status="RUN_FAILED", detail=(result.stdout + result.stderr).strip()[-2000:])
        else:
            report = json.loads(Path(f"{stem}.json").read_text(encoding="utf-8"))
            attributed = report.get("attribution")
            if expect == "refused":
                matched = result.returncode == 0 and any(attribution in reason for reason in report["refusals"])
            else:
                matched = result.returncode == 0 and attributed == attribution
            row.update(outcome=report["status"], attribution=attributed, status="PASS" if matched else "FAIL")
            if report["status"] == "REFUSED":
                row["refusals"] = report["refusals"]
        rows.append(row)
    return rows


def write_summary(out: Path, sha: str, rows: list[dict[str, object]]) -> bool:
    passed = all(row["status"] == "PASS" for row in rows)
    summary = {"source_sha": sha, "manifest": str(MANIFEST.relative_to(ROOT)), "human_clip": "NOT_RUN",
               "live_stream_lane": "NOT_RUN (no device; JVM has no paced asynchronous path)",
               "comparisons": rows, "passed": passed}
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    lines = ["# Same-input replay summary", "", f"Source `{sha}`; synthetic clip only; human clip NOT_RUN.", "",
             "| Baseline | Candidate | Expected | Outcome | Status |", "|---|---|---|---|---|"]
    lines += [f"| {r['baseline']} | {r['candidate']} | {r['expect']} | {r.get('outcome', '-')} | {r['status']} |"
              for r in rows]
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return passed


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gradlew", default=str(ROOT / "gradlew"), help="Gradle wrapper to run")
    parser.add_argument("--gradle-project-dir", type=Path, default=ROOT, help="Gradle build to run it in")
    parser.add_argument("--same-input-task", default=":kmp-facelink:sameInputReplay")
    parser.add_argument("--replay-task", default=":kmp-facelink:experimentalReplay")
    parser.add_argument("--out", type=Path, default=ROOT / "build/same-input-replay", help="output directory")
    args = parser.parse_args(argv)
    out: Path = args.out.resolve()
    arms = out / "arms"
    arms.mkdir(parents=True, exist_ok=True)
    try:
        head = run(["git", "rev-parse", "HEAD"])
        sha = head.stdout.strip()
        if head.returncode != 0 or len(sha) != 40:
            raise SetupError("cannot read the checkout SHA")
        frames = prepare_clip(out)
        decoded_rgb_arms(args, frames, arms, sha)
        observation_arms(args, out, arms, sha)
    except SetupError as error:
        print(f"same_input_replay: {error}", file=sys.stderr)
        return 2
    rows = compare_all(out, arms)
    passed = write_summary(out, sha, rows)
    for row in rows:
        print(f"{row['status']:<10} {row['baseline']} vs {row['candidate']} -> {row.get('outcome', '-')}")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
