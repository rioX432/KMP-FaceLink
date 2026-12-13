"""Mutation controls for the same-input replay harness (#1034).

The arms here are committed real outputs, not values this harness generated: the FaceLink JVM ONNX raw arm on
the synthetic clip, and the Rust `facelink-replay` binary's actual output streams for observations built from
it. Each mutation changes one thing about a real stream and must be refused or reported, never passed.
"""

import copy
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance import synthetic_face_sequence
from tools.facelink_conformance.compare_arms import ArmInputError, compare, main as compare_main
from tools.facelink_conformance.observation_arm_adapter import AdapterError, build_input, convert
from tools.facelink_conformance.same_input_contract import (
    SameInputContractError,
    check_frames_file,
    load_manifest_bytes,
    parse_arm_stream_bytes,
)

ROOT = Path(__file__).resolve().parents[3]
FIXTURES = ROOT / "tools/facelink_conformance/fixtures/same_input"
MANIFEST_BYTES = (FIXTURES / "synthetic_cartoon_face_v1.manifest.json").read_bytes()
ARM_BYTES = (FIXTURES / "facelink-onnx-image.arm.jsonl").read_bytes()
RUST_OUTPUTS = {preset: FIXTURES / f"observations-{preset}.rust.jsonl" for preset in ("baseline", "legacy-one-euro")}
FRAME_MS = synthetic_face_sequence.FRAME_INTERVAL_MS


def rows(data: bytes) -> list[dict]:
    return [json.loads(line) for line in data.decode("utf-8").splitlines()]


def dump(lines: list[dict]) -> bytes:
    return ("\n".join(json.dumps(line, separators=(",", ":")) for line in lines) + "\n").encode("utf-8")


def mutate(change) -> bytes:
    lines = rows(ARM_BYTES)
    change(lines)
    return dump(lines)


def tracked(lines: list[dict]) -> list[dict]:
    return [line for line in lines[1:] if line["status"] == "TRACKED"]


def observation_arm(preset: str) -> bytes:
    """The committed real Rust output for `preset`, through the reference external adapter."""
    observations = build_input(load_manifest_bytes(MANIFEST_BYTES), ARM_BYTES, "raw", preset)
    return convert(MANIFEST_BYTES, ARM_BYTES, "raw", observations, RUST_OUTPUTS[preset], f"rust-{preset}")


def by_frame(lines: list[dict], frame_id: str) -> dict:
    return next(line for line in lines[1:] if line["frame_id"] == frame_id)


class RefusalAssertions(unittest.TestCase):
    def assert_refused(self, candidate: bytes, fragment: str, baseline: bytes = ARM_BYTES) -> dict:
        report = compare(MANIFEST_BYTES, baseline, candidate)
        self.assertEqual("REFUSED", report["status"])
        self.assertTrue(any(fragment in reason for reason in report["refusals"]), report["refusals"])
        return report


class ClipTest(unittest.TestCase):
    def test_committed_manifest_is_exactly_what_the_generator_produces(self):
        with tempfile.TemporaryDirectory() as folder:
            frames = Path(folder) / "frames.rgba"
            code = synthetic_face_sequence.main(["--frames-out", str(frames), "--check",
                                                 str(FIXTURES / "synthetic_cartoon_face_v1.manifest.json")])
            self.assertEqual(0, code)
            data = frames.read_bytes()
        manifest = load_manifest_bytes(MANIFEST_BYTES)
        check_frames_file(manifest, data, lambda value: hashlib.sha256(value).hexdigest())
        self.assertTrue(manifest["synthetic"])
        self.assertFalse(manifest["human_data"])

    def test_changed_decoded_pixel_or_omitted_input_frame_is_refused(self):
        manifest = load_manifest_bytes(MANIFEST_BYTES)
        size = 4 * manifest["camera"]["width"] * manifest["camera"]["height"]
        data = b"".join(synthetic_face_sequence.render_frame(step) for index, step in
                        enumerate(synthetic_face_sequence.MOTION_SCRIPT)
                        if index not in synthetic_face_sequence.DROPPED_FRAME_IDS)
        digest = lambda value: hashlib.sha256(value).hexdigest()  # noqa: E731
        changed = bytearray(data)
        changed[size + 7] ^= 1
        with self.assertRaises(SameInputContractError):
            check_frames_file(manifest, bytes(changed), digest)
        with self.assertRaises(SameInputContractError):
            check_frames_file(manifest, data[size:], digest)

    def test_manifest_rejects_late_pre_roll_pixels_on_a_dropped_frame_and_unauthorized_human_data(self):
        value = json.loads(MANIFEST_BYTES)
        late = copy.deepcopy(value)
        late["frames"][5]["phase"] = "PRE_ROLL"
        dropped = copy.deepcopy(value)
        dropped["frames"][10]["decoded_sha256"] = "0" * 64
        human = copy.deepcopy(value)
        human.update(synthetic=False, human_data=True)
        human["source"]["kind"] = "AUTHORIZED_CAPTURE"
        for broken in (late, dropped, human):
            with self.assertRaises(SameInputContractError):
                load_manifest_bytes(json.dumps(broken).encode())


class ParityAndDifferenceTest(unittest.TestCase):
    def test_identical_arms_reach_parity_with_full_denominators(self):
        report = compare(MANIFEST_BYTES, ARM_BYTES, ARM_BYTES)
        self.assertEqual("PARITY_PASS", report["status"])
        counts = report["counts"]
        self.assertEqual((16, 15, 1, 2), (counts["manifest_frames"], counts["admitted_frames"],
                                          counts["dropped_at_source"], counts["pre_roll_frames"]))
        self.assertGreater(counts["eligible_both_tracked"], 0)
        self.assertIn("UNTRACKED", counts["result_status"]["baseline"])
        self.assertFalse(report["human_qualification"])
        self.assertIn("parity, not", report["claim"])

    def test_reference_consumer_fixture_is_the_rust_output_for_exactly_these_observations(self):
        for preset, path in RUST_OUTPUTS.items():
            observations = build_input(load_manifest_bytes(MANIFEST_BYTES), ARM_BYTES, "raw", preset)
            header = json.loads(path.read_text(encoding="utf-8").splitlines()[0])
            self.assertEqual("rust", header["implementation"])
            self.assertEqual(hashlib.sha256(observations).hexdigest(), header["input_sha256"])

    def test_real_changed_filter_differs_only_on_the_corrected_stage(self):
        report = compare(MANIFEST_BYTES, observation_arm("baseline"), observation_arm("legacy-one-euro"))
        self.assertEqual("DIFFERENCES_ATTRIBUTED", report["status"])
        self.assertEqual(["CORRECTION"], report["attribution"])
        self.assertEqual(0, report["stages"]["raw"]["frames_with_difference"])
        self.assertGreater(report["stages"]["output"]["frames_with_difference"], 0)

    def test_external_baseline_reproduces_the_observations_it_consumed(self):
        arm = parse_arm_stream_bytes(observation_arm("baseline"))
        source = parse_arm_stream_bytes(ARM_BYTES)
        self.assertEqual([r["raw"] for r in source.records], [r["output"] for r in arm.records])

    def test_known_timing_shift_shows_as_event_delay_without_alignment(self):
        def blink(values):
            def change(lines):
                for frame_id, value in values.items():
                    record = by_frame(lines, frame_id)
                    record["raw"]["eyeBlinkLeft"] = record["output"]["eyeBlinkLeft"] = value
            return mutate(change)

        open_, closed = 0.1, 0.9
        frames = ("11", "12", "13", "14", "15")
        baseline = blink(dict(zip(frames, (open_, closed, open_, open_, open_))))
        lagged = blink(dict(zip(frames, (open_, open_, closed, open_, open_))))
        protocol = (ROOT / "tools/facelink_evaluation/protocols/face-quality-protocol-v1.json").read_bytes()
        report = compare(MANIFEST_BYTES, baseline, lagged, protocol)
        event = report["events"]["blink_left"]
        self.assertEqual((1, 1, 1), (event["baseline_events"], event["candidate_events"], event["matched"]))
        self.assertEqual([FRAME_MS], event["onset_delay_ms"])
        self.assertNotEqual("PARITY_PASS", report["status"])


class MutationTest(RefusalAssertions):
    def test_changed_decoded_hash_in_header_or_record(self):
        self.assert_refused(mutate(lambda l: l[0].update(lane_input_sha256="1" * 64)), "decoded frames differ")
        self.assert_refused(mutate(lambda l: l[2].update(input_sha256="2" * 64)), "changed decoded pixels")

    def test_swapped_anatomy(self):
        def swap(lines):
            for record in tracked(lines):
                for stage in ("raw", "output"):
                    values = record[stage]
                    values["eyeBlinkLeft"], values["eyeBlinkRight"] = values["eyeBlinkRight"], values["eyeBlinkLeft"]
        self.assert_refused(mutate(swap), "swapped anatomy")
        self.assert_refused(mutate(lambda l: l[0].update(mirrored_before_inference=True)), "mirroring")

    def test_missing_coefficients_are_never_zero(self):
        untracked = next(i for i, line in enumerate(rows(ARM_BYTES)) if i and line["status"] == "UNTRACKED")
        zero = {name: 0.0 for name in tracked(rows(ARM_BYTES))[0]["raw"]}
        with self.assertRaises(ArmInputError):
            compare(MANIFEST_BYTES, ARM_BYTES, mutate(lambda l: l[untracked].update(raw=zero, output=zero)))
        zero_filled = mutate(lambda l: l[untracked].update(status="TRACKED", raw=zero, output=zero))
        report = compare(MANIFEST_BYTES, ARM_BYTES, zero_filled)
        self.assertEqual("PARITY_FAIL", report["status"])
        self.assertEqual(1, report["counts"]["tracking_status_mismatch"])

        def drop_channel(lines):
            for record in tracked(lines)[2:4]:
                del record["raw"]["jawOpen"], record["output"]["jawOpen"]
        report = compare(MANIFEST_BYTES, ARM_BYTES, mutate(drop_channel))
        self.assertEqual("PARITY_FAIL", report["status"])
        self.assertEqual(2, report["stages"]["output"]["channels"]["jawOpen"]["baseline_only"])

    def test_duplicated_out_of_order_and_stale_session(self):
        self.assert_refused(mutate(lambda l: l.insert(5, copy.deepcopy(l[4]))), "repeated frame")
        self.assert_refused(mutate(lambda l: l.__setitem__(slice(3, 5), [l[4], l[3]])), "out of order")
        self.assert_refused(mutate(lambda l: l[6].update(session_id="old-session")), "stale session")
        self.assert_refused(mutate(lambda l: l[0].update(source_session_id="old-session")), "stale session")
        self.assert_refused(mutate(lambda l: l[6].update(epoch_id="0")), "epoch")

    def test_callback_misjoin(self):
        def misjoin(lines):
            first, second = by_frame(lines, "4"), by_frame(lines, "8")
            for key in ("input_sha256", "raw", "output"):
                first[key], second[key] = second[key], first[key]
        self.assert_refused(mutate(misjoin), "callback misjoin (result of frame 8)")
        self.assert_refused(mutate(lambda l: by_frame(l, "3").update(source_timestamp_ms="100")), "callback misjoin")

    def test_omitted_result_and_result_for_a_dropped_frame(self):
        self.assert_refused(mutate(lambda l: l.pop(7)), "omitted result")

        def ghost(lines):
            record = copy.deepcopy(by_frame(lines, "9"))
            record.update(frame_id="10", source_timestamp_ms=str(10 * FRAME_MS))
            lines.insert(11, record)
        self.assert_refused(mutate(ghost), "dropped at the source")

    def test_double_correction_is_refused(self):
        temporal = {"id": "live-smoother:Ema(alpha=0.5)", "kind": "TEMPORAL"}

        def doubled(lines):
            lines[0]["upstream_corrections"] = [temporal]
            lines[0]["corrections"] = [{"id": "observation-processor:LEGACY_ONE_EURO", "kind": "TEMPORAL"}]
        with self.assertRaises(ArmInputError):
            compare(MANIFEST_BYTES, ARM_BYTES, mutate(doubled))
        corrected = mutate(lambda l: l[0].update(corrections=[temporal]))
        observations = build_input(load_manifest_bytes(MANIFEST_BYTES), corrected, "output", "legacy-one-euro")
        with self.assertRaises(AdapterError):  # The Rust output was produced from raw observations, not these.
            convert(MANIFEST_BYTES, corrected, "output", observations, RUST_OUTPUTS["legacy-one-euro"], "rust")

    def test_unavailable_lane_and_incomparable_sources_are_refused(self):
        def unavailable(lines):
            lines[0].update(running_mode="LIVE_STREAM", execution="PACED_ASYNC", lane_status="UNAVAILABLE",
                            unavailable_reason="no device", timing_clock_id=None)
            del lines[1:]
        report = self.assert_refused(mutate(unavailable), "UNAVAILABLE (NOT_RUN)")
        self.assertNotIn("stages", report)
        observation = observation_arm("baseline")
        self.assert_refused(observation, "lanes differ")

    def test_live_stream_claimed_from_an_offline_run_is_invalid(self):
        with self.assertRaises(ArmInputError):
            compare(MANIFEST_BYTES, ARM_BYTES, mutate(lambda l: l[0].update(running_mode="LIVE_STREAM")))


class CliTest(unittest.TestCase):
    def test_cli_writes_json_and_markdown_and_honours_the_expectation(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            manifest, arm = folder / "manifest.json", folder / "arm.jsonl"
            manifest.write_bytes(MANIFEST_BYTES)
            arm.write_bytes(ARM_BYTES)
            args = ["--manifest", str(manifest), "--baseline", str(arm), "--candidate", str(arm),
                    "--report-out", str(folder / "report.json"), "--markdown-out", str(folder / "report.md")]
            self.assertEqual(0, compare_main(args + ["--expect", "parity"]))
            self.assertEqual(1, compare_main(args + ["--expect", "difference"]))
            self.assertIn("PARITY_PASS", (folder / "report.md").read_text(encoding="utf-8"))
            result = subprocess.run([sys.executable, "-m", "tools.facelink_conformance.compare_arms", *args,
                                     "--expect", "parity"], cwd=ROOT, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode, result.stderr)


if __name__ == "__main__":
    unittest.main()
