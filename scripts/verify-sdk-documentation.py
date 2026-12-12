#!/usr/bin/env python3
"""Verify source-bound SDK documentation contracts that must not silently drift."""

from __future__ import annotations

import re
import sys
from pathlib import Path


CURRENT_DOCUMENTS = (
    ".github/workflows/ci.yml",
    ".github/workflows/publish-github-packages.yml",
    "AGENTS.md",
    "README.md",
    "docs/api-overview.md",
    "docs/migration.md",
    "docs/quality-gates.md",
    "docs/quick-start-android.md",
    "docs/quick-start-integration.md",
    "docs/quick-start-ios.md",
    "docs/research/kotlin-wasm-web-target.md",
    "docs/troubleshooting.md",
    "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceLandmark.kt",
    "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceTrackingData.kt",
    "kmp-facelink/src/jvmMain/kotlin/io/github/kmpfacelink/internal/onnx/OnnxModelLoader.kt",
    "kmp-facelink/src/jvmMain/resources/META-INF/LICENSES/OpenSeeFace.txt",
    "scripts/setup-openseeface-models.sh",
    "tools/calibration/README.md",
    "tools/calibration/CAPTURE_RUNBOOK.md",
)

RESEARCH_DIRECTORY = "docs/research"

# Research documents promoted to current guidance. Promotion is deliberately a code change here, so a
# reviewer sees it: every other research document must stay historical (#963).
CURRENT_RESEARCH_DOCUMENTS = ("docs/research/kotlin-wasm-web-target.md",)

# The first non-empty line after the title must classify the document. The date is when the
# classification was made; the owner is who answers for it.
RESEARCH_STATUS = re.compile(
    r"^> \*\*Research status: (current|historical)\*\* — classified (\d{4}-\d{2}-\d{2}) "
    r"\(owner: ([A-Za-z0-9-]+), #963\)"
)

# Language a current document must not use: each phrase states an outcome no source check can back.
# Matching is case-insensitive on whole words, after collapsing line breaks.
GUARANTEE_LANGUAGE = (
    "guarantee",
    "guarantees",
    "guaranteed",
    "guaranteeing",
    "always accurate",
    "100% accurate",
    "production-ready",
    "production ready",
    "first-ever",
    "ARKit-quality",
    "zero latency",
)

OPENSEEFACE_REVISION = "85aa70fc67582d046e771ea73625182a0d8f7475"
OPENSEEFACE_DETECTION_SHA256 = "0e8e4806766d85ab067a52c7af0dcb59eb7f9dfe580b44f20a8e6ab712d89809"
OPENSEEFACE_LANDMARK_SHA256 = "5aa0ab2594acaf2e1d3916a8de592cffeb1f1a7a7f778cad2f37948bff6549d1"


def catalog_version(catalog: str, name: str) -> str:
    match = re.search(rf'(?m)^{re.escape(name)}\s*=\s*"([^"]+)"$', catalog)
    if match is None:
        raise ValueError(f"version catalog does not define {name}")
    return match.group(1)


def project_version(properties: str) -> str:
    match = re.search(r"(?m)^VERSION_NAME=(\S+)$", properties)
    if match is None:
        raise ValueError("gradle.properties does not define VERSION_NAME")
    return match.group(1)


def contract_violations(
    documents: dict[str, str],
    *,
    mediapipe: str,
    camera_x: str,
    version: str,
) -> list[str]:
    violations: list[str] = []

    def flowed(path: str) -> str:
        """The document with line breaks, indentation and KDoc leaders collapsed to single spaces.

        A required sentence is a claim, and a claim does not stop being made because the formatter
        wrapped it. Matching the raw text meant a phrase that happened to straddle a line break —
        `ARKit` at the end of one KDoc line, `adapter` after the ` * ` of the next — was reported
        missing while it was sitting right there. Collapsing first makes the check about the words.
        """
        return re.sub(r"\s+", " ", re.sub(r"(?m)^\s*\*[ \t]?", " ", documents[path]))

    def require(path: str, token: str) -> None:
        if re.sub(r"\s+", " ", token) not in flowed(path):
            violations.append(f"{path}: missing required text {token!r}")

    def reject(path: str, token: str) -> None:
        if re.sub(r"\s+", " ", token) in flowed(path):
            violations.append(f"{path}: forbidden stale text {token!r}")

    require("AGENTS.md", f"MediaPipe {mediapipe}, CameraX {camera_x}")
    require("AGENTS.md", "./gradlew sdkQualityCheck")
    require("AGENTS.md", "kmp-facelink-capture")
    require("AGENTS.md", "./scripts/setup-openseeface-models.sh")
    reject("AGENTS.md", "30-60fps real-time tracking")
    reject("AGENTS.md", "kmp-facelink-actions` include `wasmJs")

    require("README.md", "shared API does not imply equal estimator capability")
    require("README.md", "ARFaceTrackingConfiguration.isSupported")
    require("README.md", "docs/quality-gates.md")
    require("README.md", OPENSEEFACE_REVISION)
    require("README.md", "mechanics only")
    reject("README.md", "TrueDepth front camera (face tracking)")
    reject("README.md", "recording (+ Wasm)")

    require("docs/quick-start-android.md", f"kmp-facelink:{version}")
    require("docs/quick-start-android.md", f"Vision **{mediapipe}**")
    require("docs/quick-start-android.md", "`enhancerConfig` | `None`")

    require("docs/quick-start-integration.md", f'kmp-facelink = "{version}"')
    require("docs/quick-start-ios.md", "ARFaceTrackingConfiguration.isSupported")
    reject("docs/quick-start-ios.md", "TrueDepth front camera only")
    reject("docs/quick-start-ios.md", "Device with TrueDepth")

    require("docs/api-overview.md", "event.actionId")
    require("docs/api-overview.md", "actionId = \"victory\"")
    require("docs/api-overview.md", "Pinned ONNX resource missing/mismatched")
    reject("docs/api-overview.md", "event.bindingId")
    reject("docs/api-overview.md", "No TrueDepth camera")

    # kmp-facelink-actions has no wasmJs target; the Wasm research note once said it compiled there.
    reject("docs/research/kotlin-wasm-web-target.md", ":kmp-facelink-actions:compileKotlinWasmJs")
    reject("docs/research/kotlin-wasm-web-target.md", ":kmp-facelink-actions:wasmJsBrowserTest")

    require("docs/troubleshooting.md", "ARFaceTrackingConfiguration.isSupported")
    require("docs/troubleshooting.md", "./scripts/setup-openseeface-models.sh")
    reject("docs/troubleshooting.md", "requires a TrueDepth front camera")

    face_landmark = "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceLandmark.kt"
    face_tracking = "kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceTrackingData.kt"
    for path in (face_landmark, face_tracking):
        require(path, "current iOS ARKit adapter")
        require(path, "image-normalized")
        reject(path, "ARKit does not expose raw face mesh vertices")
        reject(path, "mapped from ARFaceAnchor geometry vertices")
    require(face_landmark, "face-local 3D coordinate contract")
    require(face_landmark, "image-normalized x/y coordinates and adapter-defined z")
    require(face_landmark, "0.0 does not distinguish measured zero from missing metadata")
    reject(face_landmark, "On Android (MediaPipe) this comes from the model output")
    require(face_tracking, "x/y coordinates use the SDK's image-normalized")
    require(face_tracking, "ARKit exposes native `ARFaceGeometry` vertices")

    require("docs/migration.md", "Current unreleased worktree (not published)")
    require("docs/migration.md", "already-compiled consumers must")
    for tier in ("Tier 1", "Tier 2", "Tier 3"):
        require("docs/quality-gates.md", tier)
    require("docs/quality-gates.md", "same recording")
    require("docs/quality-gates.md", "Independent and physical qualification")
    require("docs/quality-gates.md", "synthetic zero-input contract tests")

    setup_path = "scripts/setup-openseeface-models.sh"
    loader_path = (
        "kmp-facelink/src/jvmMain/kotlin/io/github/kmpfacelink/internal/onnx/"
        "OnnxModelLoader.kt"
    )
    license_path = "kmp-facelink/src/jvmMain/resources/META-INF/LICENSES/OpenSeeFace.txt"
    for token in (
        OPENSEEFACE_REVISION,
        OPENSEEFACE_DETECTION_SHA256,
        OPENSEEFACE_LANDMARK_SHA256,
    ):
        require(setup_path, token)
    for token in (OPENSEEFACE_DETECTION_SHA256, OPENSEEFACE_LANDMARK_SHA256):
        require(loader_path, token)
    require(license_path, OPENSEEFACE_REVISION)
    require(license_path, "BSD 2-Clause License")
    require(".github/workflows/ci.yml", "./scripts/setup-openseeface-models.sh")
    require(".github/workflows/publish-github-packages.yml", "./scripts/setup-openseeface-models.sh")

    require("tools/calibration/README.md", "Legacy Paired-Capture Research Tool")
    require("tools/calibration/README.md", "Withdrawn optimization guidance")
    reject("tools/calibration/README.md", "Use these to update `BlendShapeEnhancerConfig.kt` defaults")
    require("tools/calibration/CAPTURE_RUNBOOK.md", "Archived ARKit / MediaPipe")
    require("tools/calibration/CAPTURE_RUNBOOK.md", "current KMP-FaceLink guided capture")

    return violations


def research_violations(research: dict[str, str]) -> list[str]:
    """Every research document is classified; current ones carry no guarantee language (#963)."""
    violations: list[str] = []
    if not research:
        return [f"{RESEARCH_DIRECTORY}: no research documents found"]
    current: list[str] = []
    for path, text in sorted(research.items()):
        lines = text.split("\n")
        if not lines or not lines[0].startswith("# "):
            violations.append(f"{path}: must start with a '# ' title")
            continue
        status_line = next((line for line in lines[1:] if line.strip()), "")
        match = RESEARCH_STATUS.match(status_line)
        if match is None:
            violations.append(
                f"{path}: the first line after the title must be a '> **Research status: "
                "current|historical** — classified YYYY-MM-DD (owner: <login>, #963)' header"
            )
            continue
        if match.group(1) == "current":
            current.append(path)
            flowed = re.sub(r"\s+", " ", text)
            for phrase in GUARANTEE_LANGUAGE:
                if re.search(rf"(?<![\w-]){re.escape(phrase)}(?![\w-])", flowed, re.IGNORECASE):
                    violations.append(f"{path}: current research uses guarantee language {phrase!r}")
    promoted = sorted(set(current) - set(CURRENT_RESEARCH_DOCUMENTS))
    demoted = sorted(set(CURRENT_RESEARCH_DOCUMENTS) - set(current))
    if promoted:
        violations.append(
            f"{promoted}: classified current but not in CURRENT_RESEARCH_DOCUMENTS; promote deliberately"
        )
    if demoted:
        violations.append(f"{demoted}: listed in CURRENT_RESEARCH_DOCUMENTS but not classified current")
    return violations


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    try:
        documents = {
            path: (root / path).read_text(encoding="utf-8") for path in CURRENT_DOCUMENTS
        }
        catalog = (root / "gradle/libs.versions.toml").read_text(encoding="utf-8")
        properties = (root / "gradle.properties").read_text(encoding="utf-8")
        violations = contract_violations(
            documents,
            mediapipe=catalog_version(catalog, "mediapipe"),
            camera_x=catalog_version(catalog, "camerax"),
            version=project_version(properties),
        )
        research = {
            path.relative_to(root).as_posix(): path.read_text(encoding="utf-8")
            for path in sorted((root / RESEARCH_DIRECTORY).glob("*.md"))
        }
        violations += research_violations(research)
    except (OSError, ValueError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1

    if violations:
        for violation in violations:
            print(f"FAIL: {violation}", file=sys.stderr)
        return 1
    print(
        f"PASS: {len(documents)} selected documentation and model-supply tokens match source configuration; "
        f"{len(research)} research documents classified ({len(CURRENT_RESEARCH_DOCUMENTS)} current)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
