#!/usr/bin/env python3
"""Replay every shared parity fixture through the current Kotlin and Rust code and compare the fresh outputs.

The committed `rust/crates/facelink-replay/tests/parity/*.kotlin.jsonl` references are Kotlin outputs from an
earlier source revision. `cargo test` compares Rust against them, which catches Rust regressions but not a Kotlin
change that was never regenerated. This script closes that gap. For each fixture it:

1. runs the Kotlin `experimentalReplay` Gradle task on the fixture input at the current checkout;
2. runs the `facelink-replay` Rust binary built from the same checkout;
3. compares Kotlin against Rust with `compare_core_outputs.py` (abs 2e-6, rel 1e-5, never widened);
4. compares the committed Kotlin reference against the fresh Kotlin output, so a stale reference fails too.

Fixtures whose input declares `facelink-live-smoother-replay/1` (`live_*`) exercise one live `SmoothingConfig`
smoother on its own. The same Kotlin task and Rust binary run them, choosing the runner from the input header, and
their outputs are compared with `compare_live_smoother_outputs.py` under the same tolerance.

Every `tests/parity/*.reject.input.jsonl` must instead be refused by both implementations: each run fails, writes no
output, and reports that calibration produced no usable channel (these fixtures are aperture model-contract refusals).

The `facelink-face-tracking-snapshot/1` codec fixture (`tests/snapshot/face_tracking_snapshots.kotlin.jsonl`) is
checked the same way: the Kotlin `exportFaceTrackingSnapshots` task (in the same Gradle project as the replay task
unless `--snapshot-task` names another) writes the synthetic `FaceTrackingData` cases fresh, the Rust binary
decodes and re-encodes that file, and `compare_face_tracking_snapshots.py` compares Kotlin with Rust and the
committed reference with the fresh Kotlin output, exactly (numbers as `f32` bit patterns).

A JSON summary with both implementations' source SHA, the toolchains and one row per fixture is written to
`<out>/summary.json`. Exit status: 0 all fixtures match, 1 any mismatch or failed run, 2 setup error.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path
from typing import Sequence

ROOT = Path(__file__).resolve().parents[1]
PARITY_DIR = ROOT / "rust/crates/facelink-replay/tests/parity"
SHARED_INPUTS = ROOT / "kmp-facelink-cbridge/conformance/experimental/inputs"
RUST_DIR = ROOT / "rust"
COMPARATOR = ROOT / "tools/facelink_conformance/compare_core_outputs.py"
LIVE_SMOOTHER_COMPARATOR = ROOT / "tools/facelink_conformance/compare_live_smoother_outputs.py"
LIVE_SMOOTHER_OUTPUT_SCHEMA = "facelink-live-smoother-output/1"
SNAPSHOT_REFERENCE = ROOT / "rust/crates/facelink-replay/tests/snapshot/face_tracking_snapshots.kotlin.jsonl"
SNAPSHOT_COMPARATOR = ROOT / "tools/facelink_conformance/compare_face_tracking_snapshots.py"
SNAPSHOT_TASK_NAME = "exportFaceTrackingSnapshots"
REFERENCE_SUFFIX = ".kotlin.jsonl"
REJECT_SUFFIX = ".reject.input.jsonl"
REJECT_REASON = "calibration produced no usable channel"
_SHA1 = re.compile(r"^[0-9a-f]{40}$")


class SetupError(Exception):
    pass


def fixtures() -> list[tuple[str, Path, Path]]:
    """(name, input, committed Kotlin reference) for every committed reference, sorted by name."""
    found = []
    for reference in sorted(PARITY_DIR.glob(f"*{REFERENCE_SUFFIX}")):
        name = reference.name[: -len(REFERENCE_SUFFIX)]
        candidates = (PARITY_DIR / f"{name}.input.jsonl", SHARED_INPUTS / f"{name}.jsonl")
        source = next((path for path in candidates if path.is_file()), None)
        if source is None:
            raise SetupError(f"no input for committed reference {reference.relative_to(ROOT)}")
        found.append((name, source, reference))
    if not found:
        raise SetupError(f"no committed references under {PARITY_DIR.relative_to(ROOT)}")
    return found


def reject_fixtures() -> list[tuple[str, Path]]:
    """(name, input) for every committed input that both implementations must refuse, sorted by name."""
    return [(path.name[: -len(REJECT_SUFFIX)], path) for path in sorted(PARITY_DIR.glob(f"*{REJECT_SUFFIX}"))]


def run(command: Sequence[str], cwd: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(list(command), cwd=cwd, text=True, capture_output=True, check=False)


def head_sha() -> str:
    result = run(["git", "rev-parse", "HEAD"], ROOT)
    sha = result.stdout.strip()
    if result.returncode != 0 or not _SHA1.match(sha):
        raise SetupError(f"cannot read the checkout SHA: {result.stderr.strip()}")
    return sha


def version(command: Sequence[str], cwd: Path) -> str:
    result = run(command, cwd)
    return result.stdout.strip() if result.returncode == 0 else "unavailable"


def build_rust() -> Path:
    result = run(["cargo", "build", "--locked", "--release", "-p", "facelink-replay"], RUST_DIR)
    if result.returncode != 0:
        raise SetupError(f"cargo build failed:\n{result.stderr}")
    binary = RUST_DIR / "target/release/facelink-replay"
    if not binary.is_file():
        raise SetupError(f"missing Rust binary {binary}")
    return binary


def comparator_for(reference: Path) -> Path:
    """The comparator for the output schema the reference header declares; unreadable files go to the core one."""
    try:
        with reference.open(encoding="utf-8") as handle:
            header = json.loads(handle.readline())
    except (OSError, UnicodeDecodeError, ValueError):
        return COMPARATOR
    is_live = isinstance(header, dict) and header.get("schema_version") == LIVE_SMOOTHER_OUTPUT_SCHEMA
    return LIVE_SMOOTHER_COMPARATOR if is_live else COMPARATOR


def compare(reference: Path, candidate: Path, report: Path) -> tuple[int, str]:
    comparator = comparator_for(reference)
    result = run([sys.executable, str(comparator), str(reference), str(candidate), "--report-out", str(report)], ROOT)
    return result.returncode, (result.stdout + result.stderr).strip()


def snapshot_task_for(replay_task: str) -> str:
    """The snapshot export task in the same Gradle project as `replay_task` (`:p:experimentalReplay` -> `:p:...`)."""
    project = replay_task.rsplit(":", 1)[0] if ":" in replay_task else ""
    return f"{project}:{SNAPSHOT_TASK_NAME}"


def compare_snapshots(reference: Path, candidate: Path, report: Path) -> tuple[int, str]:
    command = [sys.executable, str(SNAPSHOT_COMPARATOR), str(reference), str(candidate), "--report-out", str(report)]
    result = run(command, ROOT)
    return result.returncode, (result.stdout + result.stderr).strip()


def snapshot_row(gradlew: str, gradle_dir: Path, task: str, binary: Path, sha: str, out: Path) -> dict[str, object]:
    """Fresh Kotlin snapshot export, re-encoded by Rust, compared with Kotlin and with the committed reference."""
    name = "face_tracking_snapshots"
    kotlin_out, rust_out = out / f"{name}.kotlin.jsonl", out / f"{name}.rust.jsonl"
    row: dict[str, object] = {
        "fixture": f"{name} (codec round trip)",
        "input": str(SNAPSHOT_REFERENCE.relative_to(ROOT)),
    }
    kotlin = run(
        [gradlew, "--quiet", task, f"-PsnapshotOutput={kotlin_out}", "-PsnapshotOverwrite=true"], gradle_dir
    )
    if kotlin.returncode != 0:
        row["status"] = "RUN_FAILED"
        row["detail"] = kotlin.stderr.strip()[-2000:]
        return row
    rust = run([str(binary), "--overwrite", str(kotlin_out), str(rust_out), sha], ROOT)
    if rust.returncode != 0:
        row["status"] = "RUN_FAILED"
        row["detail"] = rust.stderr.strip()[-2000:]
        return row
    parity_code, parity_text = compare_snapshots(kotlin_out, rust_out, out / f"{name}.kotlin-vs-rust.json")
    drift_code, drift_text = compare_snapshots(SNAPSHOT_REFERENCE, kotlin_out, out / f"{name}.committed-vs-kotlin.json")
    row["kotlin_vs_rust"] = "MATCH" if parity_code == 0 else f"MISMATCH({parity_code})"
    row["committed_vs_kotlin"] = "MATCH" if drift_code == 0 else f"MISMATCH({drift_code})"
    row["status"] = "PASS" if parity_code == 0 and drift_code == 0 else "FAIL"
    if row["status"] != "PASS":
        failing = [(parity_code, f"kotlin vs rust: {parity_text}"), (drift_code, f"committed vs kotlin: {drift_text}")]
        row["detail"] = "\n".join(text for code, text in failing if code != 0)[-2000:]
    return row


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gradlew", default=str(ROOT / "gradlew"), help="Gradle wrapper to run")
    parser.add_argument("--gradle-project-dir", type=Path, default=ROOT, help="Gradle build to run it in")
    parser.add_argument("--replay-task", default=":kmp-facelink:experimentalReplay", help="Kotlin replay task path")
    parser.add_argument(
        "--snapshot-task",
        help=f"Kotlin snapshot export task (default: {SNAPSHOT_TASK_NAME} in the replay task's project)",
    )
    parser.add_argument("--out", type=Path, default=ROOT / "build/kotlin-rust-parity", help="output directory")
    args = parser.parse_args(argv)

    out: Path = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    try:
        sha = head_sha()
        cases = fixtures()
        binary = build_rust()
    except SetupError as error:
        print(f"kotlin_rust_parity: {error}", file=sys.stderr)
        return 2

    def run_both(source: Path, kotlin_out: Path, rust_out: Path):
        kotlin = run(
            [
                args.gradlew, "--quiet", args.replay_task,
                f"-PreplayInput={source.relative_to(ROOT)}",
                f"-PreplayOutput={kotlin_out}",
                f"-PreplaySourceSha={sha}",
                "-PreplayOverwrite=true",
            ],
            args.gradle_project_dir,
        )
        return kotlin, run([str(binary), "--overwrite", str(source), str(rust_out), sha], ROOT)

    rows = []
    for name, source, reference in cases:
        kotlin_out, rust_out = out / f"{name}.kotlin.jsonl", out / f"{name}.rust.jsonl"
        row: dict[str, object] = {"fixture": name, "input": str(source.relative_to(ROOT))}
        kotlin, rust = run_both(source, kotlin_out, rust_out)
        if kotlin.returncode != 0 or rust.returncode != 0:
            row["status"] = "RUN_FAILED"
            row["detail"] = (kotlin.stderr if kotlin.returncode else rust.stderr).strip()[-2000:]
            rows.append(row)
            continue
        parity_code, parity_text = compare(kotlin_out, rust_out, out / f"{name}.kotlin-vs-rust.json")
        drift_code, drift_text = compare(reference, kotlin_out, out / f"{name}.committed-vs-kotlin.json")
        row["kotlin_vs_rust"] = "MATCH" if parity_code == 0 else f"MISMATCH({parity_code})"
        row["committed_vs_kotlin"] = "MATCH" if drift_code == 0 else f"MISMATCH({drift_code})"
        row["status"] = "PASS" if parity_code == 0 and drift_code == 0 else "FAIL"
        if row["status"] != "PASS":
            failing = [(parity_code, f"kotlin vs rust: {parity_text}"), (drift_code, f"committed vs kotlin: {drift_text}")]
            row["detail"] = "\n".join(text for code, text in failing if code != 0)[-2000:]
        rows.append(row)

    for name, source in reject_fixtures():
        kotlin_out, rust_out = out / f"{name}.reject.kotlin.jsonl", out / f"{name}.reject.rust.jsonl"
        for stale in (kotlin_out, rust_out):
            stale.unlink(missing_ok=True)
        kotlin, rust = run_both(source, kotlin_out, rust_out)
        problems = []
        for label, result, produced in (("kotlin", kotlin, kotlin_out), ("rust", rust, rust_out)):
            if result.returncode == 0 or produced.exists():
                problems.append(f"{label} accepted an input it must refuse")
            elif REJECT_REASON not in result.stdout + result.stderr:
                problems.append(f"{label} failed for another reason: {(result.stdout + result.stderr).strip()[-500:]}")
        row = {"fixture": f"{name} (reject)", "input": str(source.relative_to(ROOT))}
        row["status"] = "PASS" if not problems else "FAIL"
        if problems:
            row["detail"] = "\n".join(problems)[-2000:]
        rows.append(row)

    snapshot_task = args.snapshot_task or snapshot_task_for(args.replay_task)
    rows.append(snapshot_row(args.gradlew, args.gradle_project_dir, snapshot_task, binary, sha, out))

    summary = {
        "source_sha": sha,
        "rustc": version(["rustc", "--version"], RUST_DIR),
        "cargo": version(["cargo", "--version"], RUST_DIR),
        "fixtures": rows,
        "passed": all(row["status"] == "PASS" for row in rows),
    }
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    for row in rows:
        print(f"{row['status']:<10} {row['fixture']}")
        if "detail" in row:
            print(f"           {row['detail']}")
    print(f"{sum(row['status'] == 'PASS' for row in rows)}/{len(rows)} fixtures match at {sha}")
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
