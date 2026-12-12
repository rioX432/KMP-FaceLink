from __future__ import annotations

import importlib.util
import pathlib
import unittest


SCRIPT = pathlib.Path(__file__).with_name("verify-sdk-documentation.py")
SPEC = importlib.util.spec_from_file_location("verify_sdk_documentation", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


def valid_documents() -> dict[str, str]:
    documents = {path: "" for path in MODULE.CURRENT_DOCUMENTS}
    documents["AGENTS.md"] = (
        "MediaPipe 0.10.35, CameraX 1.5.1\n"
        "./gradlew sdkQualityCheck\n"
        "kmp-facelink-capture\n"
        "./scripts/setup-openseeface-models.sh\n"
    )
    documents["README.md"] = (
        "shared API does not imply equal estimator capability\n"
        "ARFaceTrackingConfiguration.isSupported\n"
        "docs/quality-gates.md\n"
        f"{MODULE.OPENSEEFACE_REVISION}\n"
        "mechanics only\n"
    )
    documents["docs/quick-start-android.md"] = (
        "kmp-facelink:0.3.0\n"
        "Vision **0.10.35**\n"
        "`enhancerConfig` | `None`\n"
    )
    documents["docs/quick-start-integration.md"] = 'kmp-facelink = "0.3.0"'
    documents["docs/quick-start-ios.md"] = "ARFaceTrackingConfiguration.isSupported"
    documents["docs/api-overview.md"] = (
        "recorder.stop()\nsession.play(speed = 1f, loop = false)\nPinned ONNX resource missing/mismatched"
    )
    documents["docs/troubleshooting.md"] = (
        "ARFaceTrackingConfiguration.isSupported\n./scripts/setup-openseeface-models.sh"
    )
    documents[
        "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceLandmark.kt"
    ] = (
        "current iOS ARKit adapter\n"
        "image-normalized\n"
        "face-local 3D coordinate contract\n"
        "image-normalized x/y coordinates and adapter-defined z\n"
        "0.0 does not distinguish measured zero from missing metadata\n"
    )
    documents[
        "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceTrackingData.kt"
    ] = (
        "current iOS ARKit adapter\n"
        "image-normalized\n"
        "x/y coordinates use the SDK's image-normalized\n"
        "ARKit exposes native `ARFaceGeometry` vertices\n"
    )
    documents["docs/migration.md"] = (
        "Current unreleased worktree (not published)\n"
        "already-compiled consumers must\n"
    )
    documents["docs/quality-gates.md"] = (
        "Tier 1\nTier 2 same recording\nTier 3\n"
        "Independent and physical qualification\n"
        "synthetic zero-input contract tests\n"
    )
    documents["tools/calibration/README.md"] = (
        "Legacy Paired-Capture Research Tool\n"
        "Withdrawn optimization guidance\n"
    )
    documents["tools/calibration/CAPTURE_RUNBOOK.md"] = (
        "Archived ARKit / MediaPipe\n"
        "current KMP-FaceLink guided capture\n"
    )
    setup_contract = "\n".join(
        (
            MODULE.OPENSEEFACE_REVISION,
            MODULE.OPENSEEFACE_DETECTION_SHA256,
            MODULE.OPENSEEFACE_LANDMARK_SHA256,
        )
    )
    documents["scripts/setup-openseeface-models.sh"] = setup_contract
    documents[
        "kmp-facelink/src/jvmMain/kotlin/io/github/kmpfacelink/internal/onnx/OnnxModelLoader.kt"
    ] = "\n".join(
        (MODULE.OPENSEEFACE_DETECTION_SHA256, MODULE.OPENSEEFACE_LANDMARK_SHA256)
    )
    documents["kmp-facelink/src/jvmMain/resources/META-INF/LICENSES/OpenSeeFace.txt"] = (
        f"{MODULE.OPENSEEFACE_REVISION}\nBSD 2-Clause License"
    )
    documents[".github/workflows/ci.yml"] = "./scripts/setup-openseeface-models.sh"
    documents[".github/workflows/publish-github-packages.yml"] = (
        "./scripts/setup-openseeface-models.sh"
    )
    return documents


class DocumentationContractTest(unittest.TestCase):
    def check(self, documents: dict[str, str]) -> list[str]:
        return MODULE.contract_violations(
            documents,
            mediapipe="0.10.35",
            camera_x="1.5.1",
            version="0.3.0",
        )

    def test_current_contract_passes(self):
        self.assertEqual([], self.check(valid_documents()))

    def test_version_drift_fails(self):
        documents = valid_documents()
        documents["docs/quick-start-android.md"] = documents["docs/quick-start-android.md"].replace(
            "0.10.35", "0.10.33"
        )
        self.assertTrue(any("Vision **0.10.35**" in item for item in self.check(documents)))

    def test_truedepth_requirement_fails(self):
        documents = valid_documents()
        documents["README.md"] += "TrueDepth front camera (face tracking)"
        self.assertTrue(any("TrueDepth" in item for item in self.check(documents)))

    def test_arkit_geometry_is_not_described_as_unavailable(self):
        documents = valid_documents()
        documents[
            "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceTrackingData.kt"
        ] += "ARKit does not expose raw face mesh vertices"
        self.assertTrue(any("raw face mesh" in item for item in self.check(documents)))

    def test_arkit_geometry_is_not_claimed_as_mapped_to_normalized_landmarks(self):
        documents = valid_documents()
        documents[
            "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceLandmark.kt"
        ] += "mapped from ARFaceAnchor geometry vertices"
        self.assertTrue(any("mapped from ARFaceAnchor" in item for item in self.check(documents)))

    def test_optional_android_landmark_metadata_is_not_described_as_always_observed(self):
        documents = valid_documents()
        documents[
            "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceLandmark.kt"
        ] += "On Android (MediaPipe) this comes from the model output"
        self.assertTrue(any("comes from the model output" in item for item in self.check(documents)))

    def test_measurement_tier_omission_fails(self):
        documents = valid_documents()
        documents["docs/quality-gates.md"] = documents["docs/quality-gates.md"].replace(
            "Tier 3", "Release"
        )
        self.assertTrue(any("Tier 3" in item for item in self.check(documents)))

    def test_model_digest_drift_fails(self):
        documents = valid_documents()
        documents["scripts/setup-openseeface-models.sh"] = documents[
            "scripts/setup-openseeface-models.sh"
        ].replace(MODULE.OPENSEEFACE_LANDMARK_SHA256, "0" * 64)
        self.assertTrue(any("scripts/setup-openseeface-models.sh" in item for item in self.check(documents)))

    def test_publication_without_model_setup_fails(self):
        documents = valid_documents()
        documents[".github/workflows/publish-github-packages.yml"] = "./gradlew publish"
        self.assertTrue(any("publish-github-packages.yml" in item for item in self.check(documents)))


    def test_removed_action_system_in_api_overview_fails(self):
        documents = valid_documents()
        documents["docs/api-overview.md"] += "\nval actionSystem = ActionSystem()"
        self.assertTrue(any("ActionSystem" in item for item in self.check(documents)))

    def test_api_overview_without_recording_example_fails(self):
        documents = valid_documents()
        documents["docs/api-overview.md"] = "Pinned ONNX resource missing/mismatched"
        self.assertTrue(any("recorder.stop()" in item for item in self.check(documents)))


CURRENT_HEADER = (
    "> **Research status: current** — classified 2026-12-12 (owner: rioX432, #963). Checked."
)
HISTORICAL_HEADER = (
    "> **Research status: historical** — classified 2026-12-12 (owner: rioX432, #963). Provenance."
)


def valid_research() -> dict[str, str]:
    research = {
        path: f"# Current note\n\n{CURRENT_HEADER}\n\nThe tracker is experimental.\n"
        for path in MODULE.CURRENT_RESEARCH_DOCUMENTS
    }
    research["docs/research/old-study.md"] = (
        f"# Old study\n\n{HISTORICAL_HEADER}\n\nThis backend was production-ready in 2026.\n"
    )
    return research


class ResearchClassificationTest(unittest.TestCase):
    def test_classified_research_passes(self):
        self.assertEqual([], MODULE.research_violations(valid_research()))

    def test_historical_document_may_quote_guarantee_language(self):
        research = valid_research()
        research["docs/research/old-study.md"] += "Delivery is guaranteed.\n"
        self.assertEqual([], MODULE.research_violations(research))

    def test_missing_header_fails(self):
        research = valid_research()
        research["docs/research/old-study.md"] = "# Old study\n\nStatus: research complete\n"
        self.assertTrue(
            any("old-study.md: the first line after the title" in item
                for item in MODULE.research_violations(research))
        )

    def test_header_must_be_first_line_after_title(self):
        research = valid_research()
        research["docs/research/old-study.md"] = (
            f"# Old study\n\n**Issue:** #1\n\n{HISTORICAL_HEADER}\n"
        )
        self.assertTrue(any("old-study.md" in item for item in MODULE.research_violations(research)))

    def test_malformed_date_fails(self):
        research = valid_research()
        research["docs/research/old-study.md"] = research["docs/research/old-study.md"].replace(
            "2026-12-12", "December 2026"
        )
        self.assertTrue(any("old-study.md" in item for item in MODULE.research_violations(research)))

    def test_unknown_status_fails(self):
        research = valid_research()
        research["docs/research/old-study.md"] = research["docs/research/old-study.md"].replace(
            "historical", "draft"
        )
        self.assertTrue(any("old-study.md" in item for item in MODULE.research_violations(research)))

    def test_guarantee_language_in_current_document_fails(self):
        for phrase in ("Guaranteed 60 fps", "production\nready", "is always accurate", "first-ever"):
            with self.subTest(phrase=phrase):
                research = valid_research()
                path = MODULE.CURRENT_RESEARCH_DOCUMENTS[0]
                research[path] += f"{phrase}\n"
                self.assertTrue(
                    any("guarantee language" in item for item in MODULE.research_violations(research))
                )

    def test_longer_word_is_not_a_guarantee_phrase(self):
        research = valid_research()
        research[MODULE.CURRENT_RESEARCH_DOCUMENTS[0]] += "The first-everyday check passes.\n"
        self.assertEqual([], MODULE.research_violations(research))

    def test_unlisted_promotion_to_current_fails(self):
        research = valid_research()
        research["docs/research/old-study.md"] = research["docs/research/old-study.md"].replace(
            "Research status: historical", "Research status: current"
        ).replace("production-ready", "experimental")
        self.assertTrue(
            any("not in CURRENT_RESEARCH_DOCUMENTS" in item for item in MODULE.research_violations(research))
        )

    def test_listed_current_document_demoted_fails(self):
        research = valid_research()
        path = MODULE.CURRENT_RESEARCH_DOCUMENTS[0]
        research[path] = research[path].replace("Research status: current", "Research status: historical")
        self.assertTrue(
            any("not classified current" in item for item in MODULE.research_violations(research))
        )

    def test_empty_research_directory_fails(self):
        self.assertTrue(MODULE.research_violations({}))


if __name__ == "__main__":
    unittest.main()
