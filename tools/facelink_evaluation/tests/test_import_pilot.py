"""The local pilot import path (#1037): CSV exports round-trip into strict dataset /2 inputs."""

import csv
import json
import subprocess
import sys
from pathlib import Path

from tools.facelink_evaluation.examples.build_synthetic_continuous_dataset import (
    SYNTHETIC_AUTHORIZATION,
    take_payload,
)
from tools.facelink_evaluation.import_pilot import PilotImportError, build_import
from tools.facelink_evaluation.tests.continuous_support import ContinuousTestCase, fast_protocol

REPO = Path(__file__).resolve().parents[3]
TASKS = ("blink", "wink_left", "wink_right", "occlusion_recovery")
PARTICIPANTS = 6


def _write_csv(path: Path, header, rows) -> None:
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(header)
        writer.writerows(rows)


def _cell(value) -> str:
    return "" if value is None else repr(value)


class PilotImportTest(ContinuousTestCase):
    def export(self, protocol: dict, data_class: str = "synthetic") -> tuple[Path, dict]:
        """A synthetic stand-in for a pilot export, written as the CSV layout the importer reads."""
        folder = self.folder / "export"
        (folder / "samples").mkdir(parents=True)
        sessions, takes, payloads = [], [], {}
        for index in range(PARTICIPANTS):
            sessions.append([f"S{index}", f"P{index}", f"D{index}", "dev", "rgb", "bright" if index % 2 else "dim"])
            for task in TASKS:
                key = f"T{index}-{task}"
                signals = [s for s in protocol["signals"] if task in s["tasks"]]
                payload = take_payload(signals, task, index, len(takes), None, 1)
                payloads[key] = payload
                rows = []
                for signal_id, traces in payload["signals"].items():
                    rows += [[t, signal_id, "reference", _cell(v), state, _cell(u)]
                             for t, v, state, u in traces["reference"]["samples"]]
                    for system in ("candidate", "baseline"):
                        rows += [[t, signal_id, system, _cell(v), state, _cell(source)]
                                 for t, v, state, source in traces["systems"][system]["samples"]]
                _write_csv(folder / "samples" / f"{key}.csv",
                           ("timestamp_ms", "signal", "stream", "value", "state", "extra"), rows)
                takes.append([key, f"S{index}", task, "evaluation", f"samples/{key}.csv"])
        _write_csv(folder / "sessions.csv", ("session_key", "participant_key", "device_key", "partition",
                                              "sensor_modality", "lighting"), sessions)
        _write_csv(folder / "takes.csv", ("take_key", "session_key", "task_id", "role", "samples_file"), takes)
        identity = {name: f"pilot-{name}" for name in protocol["identity_fields"]}
        (folder / "import.json").write_text(json.dumps({
            "data_class": data_class, "dataset_id": "pilot-import-test", "clock_id": "synthetic-clock",
            "authorization": dict(SYNTHETIC_AUTHORIZATION),
            "systems": {"candidate": identity, "baseline": dict(identity, candidate_id="pilot-baseline")},
        }))
        return folder, payloads

    def test_export_round_trips_and_scores(self) -> None:
        protocol = fast_protocol()
        folder, payloads = self.export(protocol)
        files = build_import(protocol, folder, annotators=0)
        manifest = json.loads(files["manifest.json"])
        self.assertEqual(len(manifest["takes"]), PARTICIPANTS * len(TASKS))
        for take in manifest["takes"]:
            self.assertEqual(json.loads(files[take["payload"]]), payloads[take["take_key"]])
        out = self.folder / "imported"
        for relative, data in files.items():
            (out / relative).parent.mkdir(parents=True, exist_ok=True)
            (out / relative).write_bytes(data)
        report = self.run_eval(protocol, out / "manifest.json")
        self.assertEqual(report["counts"]["participants"], PARTICIPANTS)
        self.assertEqual(report["counts"]["scored_takes"], PARTICIPANTS * len(TASKS))

    def test_malformed_exports_are_refused(self) -> None:
        protocol = fast_protocol()
        folder, _ = self.export(protocol)
        sample = folder / "samples" / "T0-blink.csv"
        sample.write_text(sample.read_text().replace(",candidate,", ",arkit,", 1))
        with self.assertRaisesRegex(PilotImportError, "unknown signal or stream"):
            build_import(protocol, folder, annotators=0)

    def test_private_output_is_never_written_inside_the_repository(self) -> None:
        protocol = fast_protocol()
        protocol_path = self.folder / "protocol.json"
        protocol_path.write_text(json.dumps(protocol))
        folder, _ = self.export(protocol)
        config = json.loads((folder / "import.json").read_text())
        config["data_class"] = "authorized_private"
        (folder / "import.json").write_text(json.dumps(config))
        result = subprocess.run(
            [sys.executable, "-m", "tools.facelink_evaluation.import_pilot", "--protocol", str(protocol_path),
             "--input", str(folder), "--output", str(REPO / "build" / "never-written"), "--annotators", "1"],
            cwd=REPO, capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("never written inside the Git working tree", result.stderr)
        self.assertFalse((REPO / "build" / "never-written").exists())
