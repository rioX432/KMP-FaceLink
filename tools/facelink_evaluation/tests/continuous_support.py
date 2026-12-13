"""Shared fixtures for the #1037 continuous-evaluation tests (synthetic only, written to temp folders)."""

from __future__ import annotations

import copy
import datetime as _dt
import json
import tempfile
import unittest
from pathlib import Path

from tools.facelink_evaluation.evaluate_continuous import continuous_evaluator_sha256, evaluate
from tools.facelink_evaluation.evaluate_events import evaluator_sha256
from tools.facelink_evaluation.examples import build_synthetic_continuous_dataset as generator
from tools.facelink_evaluation.protocol import canonical_sha256

PACKAGE = Path(__file__).resolve().parents[1]
DRAFT_V2_PATH = PACKAGE / "protocols" / "face-quality-protocol-v2.json"
TODAY = _dt.date(2026, 12, 13)
TEST_PARTICIPANTS = 12
TEST_MINIMUM_PARTICIPANTS = 6
TEST_REPLICATES = 1000


def draft_v2() -> dict:
    return json.loads(DRAFT_V2_PATH.read_text())


def fast_protocol() -> dict:
    """The draft v2 protocol with small-sample statistics so synthetic runs stay fast."""
    protocol = draft_v2()
    protocol["statistics"]["replicates"] = TEST_REPLICATES
    protocol["statistics"]["minimum_independent_participants"] = TEST_MINIMUM_PARTICIPANTS
    protocol["strata"]["condition_keys"] = ["lighting"]
    return protocol


def freeze(protocol: dict, approved_on: str = "2026-12-12") -> tuple[dict, bytes]:
    """Act as the repository owner in a test fixture: pin both evaluators and write a matching record."""
    protocol = copy.deepcopy(protocol)
    protocol["status"] = "frozen"
    protocol["evaluator_sha256"] = evaluator_sha256()
    protocol["continuous_evaluator_sha256"] = continuous_evaluator_sha256()
    approval = {
        "schema_version": "facelink-evaluation-protocol-approval/1", "protocol_id": protocol["protocol_id"],
        "protocol_version": protocol["protocol_version"], "protocol_sha256": canonical_sha256(protocol),
        "decision": "FREEZE_APPROVED", "approver_role": "repository_owner", "approver": "fixture-owner",
        "approved_on": approved_on,
    }
    return protocol, json.dumps(approval).encode()


class ContinuousTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.folder = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def dataset(self, protocol: dict, name: str = "data", **options) -> Path:
        options.setdefault("participants", TEST_PARTICIPANTS)
        return generator.write(self.folder / name, generator.build(protocol, **options))

    def run_eval(self, protocol: dict, manifest: Path, partition: str = "dev", approval: bytes | None = None,
                 **kwargs) -> dict:
        return evaluate(json.dumps(protocol).encode(), manifest, approval, kwargs.pop("today", TODAY), partition,
                        **kwargs)

    @staticmethod
    def edit_manifest(manifest: Path, mutate) -> Path:
        document = json.loads(manifest.read_text())
        mutate(document)
        manifest.write_text(json.dumps(document))
        return manifest
