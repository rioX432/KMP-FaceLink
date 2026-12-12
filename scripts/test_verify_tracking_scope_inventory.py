"""Mutation controls for scripts/verify_tracking_scope_inventory.py.

The positive case is the repository itself; each mutation changes one source or inventory field on
an in-memory copy and asserts that the verifier names the disagreement.
"""

from __future__ import annotations

import copy
import importlib.util
import json
import pathlib
import unittest


SCRIPT = pathlib.Path(__file__).with_name("verify_tracking_scope_inventory.py")
SPEC = importlib.util.spec_from_file_location("verify_tracking_scope_inventory", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)

ROOT = SCRIPT.resolve().parents[1]


class TrackingScopeInventoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.inventory = json.loads((ROOT / MODULE.INVENTORY_PATH).read_text(encoding="utf-8"))
        cls.sources = MODULE.load_sources(ROOT, cls.inventory)
        cls.tracked = MODULE.tracked_text_files(ROOT)

    def setUp(self) -> None:
        self.inv = copy.deepcopy(self.inventory)
        self.src = dict(self.sources)
        self.files = dict(self.tracked)

    def violations(self) -> list[str]:
        return MODULE.inventory_violations(self.inv, self.src, self.files)

    def assertViolation(self, fragment: str) -> None:
        found = self.violations()
        self.assertTrue(any(fragment in item for item in found), f"{fragment!r} not in {found}")

    def project(self, path: str) -> dict:
        return next(p for p in self.inv["gradleProjects"] if p["path"] == path)

    # Positive control -------------------------------------------------------------------------

    def test_repository_inventory_passes(self) -> None:
        self.assertEqual([], self.violations())

    def test_removal_order_respects_constraints(self) -> None:
        order = MODULE.removal_order(self.inv)
        for project in self.inv["gradleProjects"]:
            if project["classification"] != "out-of-scope-candidate":
                continue
            for earlier in project["removal"]["removeAfter"]:
                self.assertLess(order.index(earlier), order.index(project["path"]))

    # Settings / classification ---------------------------------------------------------------

    def test_unknown_gradle_project_fails(self) -> None:
        self.src[MODULE.SETTINGS] += '\ninclude(":kmp-facelink-newfeature")\n'
        self.assertViolation("source declares [':kmp-facelink-newfeature']")

    def test_commented_include_is_ignored(self) -> None:
        self.src[MODULE.SETTINGS] += '\n// include(":kmp-facelink-newfeature")\n'
        self.assertEqual([], self.violations())

    def test_missing_inventory_entry_fails(self) -> None:
        self.inv["gradleProjects"] = [
            p for p in self.inv["gradleProjects"] if p["path"] != ":kmp-facelink-vts"
        ]
        self.assertViolation("source declares [':kmp-facelink-vts']")

    def test_duplicate_inventory_entry_fails(self) -> None:
        self.inv["gradleProjects"].append(copy.deepcopy(self.project(":kmp-facelink-vts")))
        self.assertViolation("duplicate entry ':kmp-facelink-vts'")

    def test_unknown_classification_fails(self) -> None:
        self.project(":kmp-facelink-vts")["classification"] = "experimental"
        self.assertViolation("unknown classification 'experimental'")

    def test_candidate_without_pending_disposition_fails(self) -> None:
        self.project(":kmp-facelink-llm")["disposition"] = "retain"
        self.assertViolation("only out-of-scope candidates carry the removal-approved disposition")

    def test_unknown_included_build_fails(self) -> None:
        self.src[MODULE.SETTINGS] = self.src[MODULE.SETTINGS].replace(
            'includeBuild("gradle-plugin")', 'includeBuild("gradle-plugin")\n    includeBuild("other")'
        )
        self.assertViolation("source declares ['other']")

    # Distribution surfaces --------------------------------------------------------------------

    def test_unrecorded_publishable_module_fails(self) -> None:
        self.src[MODULE.ROOT_BUILD] = self.src[MODULE.ROOT_BUILD].replace(
            '    "kmp-facelink-bom",\n)', '    "kmp-facelink-bom",\n    "kmp-facelink-capture",\n)', 1
        )
        self.assertViolation("publishableModules: source declares ['kmp-facelink-capture']")

    def test_internal_module_marked_published_fails(self) -> None:
        self.project(":kmp-facelink-capture")["maven"] = True
        self.assertViolation("internal-measurement project must not be published")

    def test_sample_marked_swift_product_fails(self) -> None:
        self.project(":sampleShared")["swiftProduct"] = True
        self.assertViolation("sample project must not be published")

    def test_bom_constraint_removed_fails(self) -> None:
        self.src[MODULE.BOM_BUILD] = self.src[MODULE.BOM_BUILD].replace(
            '        api(project(":kmp-facelink-vts"))\n', ""
        )
        self.assertViolation("kmp-facelink-bom constraints: inventory expects [':kmp-facelink-vts']")

    def test_dokka_aggregation_drift_fails(self) -> None:
        self.src[MODULE.ROOT_BUILD] = self.src[MODULE.ROOT_BUILD].replace(
            '    dokka(project(":kmp-facelink-vts"))\n', ""
        )
        self.assertViolation("dokka(project(...)): inventory expects [':kmp-facelink-vts']")

    def test_xcframework_matrix_entry_removed_fails(self) -> None:
        self.src[MODULE.PUBLISH_WORKFLOW] = self.src[MODULE.PUBLISH_WORKFLOW].replace(
            "          - name: kmp-facelink-ifm\n            framework: KMPFaceLinkIFM\n", ""
        )
        self.assertViolation("XCFramework matrix: inventory expects ['kmp-facelink-ifm/KMPFaceLinkIFM']")

    def test_unpublished_xcframework_added_to_matrix_fails(self) -> None:
        self.src[MODULE.PUBLISH_WORKFLOW] = self.src[MODULE.PUBLISH_WORKFLOW].replace(
            "          - name: kmp-facelink-ifm\n",
            "          - name: kmp-facelink-capture\n            framework: KMPFaceLinkCapture\n"
            "          - name: kmp-facelink-ifm\n",
        )
        self.assertViolation("source declares ['kmp-facelink-capture/KMPFaceLinkCapture']")

    def test_swift_generator_order_drift_fails(self) -> None:
        self.src[MODULE.SWIFT_GENERATOR] = self.src[MODULE.SWIFT_GENERATOR].replace(
            '    "KMPFaceLinkInteract",\n', '    "KMPFaceLinkInteract",\n    "KMPFaceLinkCompose",\n'
        )
        self.assertViolation("CANONICAL_ORDER: source declares ['KMPFaceLinkCompose']")

    def test_swift_manifest_product_missing_fails(self) -> None:
        self.src[MODULE.SWIFT_MANIFEST] = self.src[MODULE.SWIFT_MANIFEST].replace(
            '.library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),', ""
        )
        self.assertViolation("Package.swift products: inventory expects ['KMPFaceLinkIFM']")

    def test_unreleased_published_framework_may_appear_in_manifest(self) -> None:
        self.src[MODULE.SWIFT_MANIFEST] = self.src[MODULE.SWIFT_MANIFEST].replace(
            '.library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),',
            '.library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),\n'
            '        .library(name: "KMPFaceLinkRecording", targets: ["KMPFaceLinkRecording"]),',
        )
        self.assertEqual([], self.violations())

    def test_unknown_swift_manifest_product_fails(self) -> None:
        self.src[MODULE.SWIFT_MANIFEST] = self.src[MODULE.SWIFT_MANIFEST].replace(
            '.library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),',
            '.library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),\n'
            '        .library(name: "KMPFaceLinkCompose", targets: ["KMPFaceLinkCompose"]),',
        )
        self.assertViolation("Package.swift products: source declares ['KMPFaceLinkCompose']")

    def test_declared_xcframework_drift_fails(self) -> None:
        self.project(":kmp-facelink-compose")["xcframework"] = None
        self.assertViolation("kmp-facelink-compose/build.gradle.kts XCFramework(...)")

    def test_missing_anchor_raises(self) -> None:
        self.src[MODULE.ROOT_BUILD] = self.src[MODULE.ROOT_BUILD].replace(
            "val publishableModules", "val shippedModules"
        )
        with self.assertRaises(ValueError):
            self.violations()

    # Dependencies and removal order -----------------------------------------------------------

    def test_dependency_drift_fails(self) -> None:
        self.project(":kmp-facelink-vmc")["dependsOn"] = [":kmp-facelink"]
        self.assertViolation("kmp-facelink-vmc/build.gradle.kts project dependencies")

    def test_retained_module_depending_on_candidate_fails(self) -> None:
        build = "kmp-facelink-avatar/build.gradle.kts"
        self.src[build] += '\n// injected\nval x = project(":kmp-facelink-voice")\n'
        self.project(":kmp-facelink-avatar")["dependsOn"].append(":kmp-facelink-voice")
        self.project(":kmp-facelink-avatar")["dependsOn"].sort()
        self.assertViolation("retained module depends on candidate :kmp-facelink-voice")

    def test_remove_after_missing_dependent_fails(self) -> None:
        self.project(":kmp-facelink-interact")["removal"]["removeAfter"] = []
        self.assertViolation(":kmp-facelink-actions depends on it, so removeAfter must include")

    def test_remove_after_cycle_fails(self) -> None:
        self.project(":kmp-facelink-pipeline")["removal"]["removeAfter"] = [":kmp-facelink-interact"]
        self.assertViolation("removeAfter cycle")

    # Inbound references ----------------------------------------------------------------------

    def test_new_unlisted_reference_fails(self) -> None:
        self.files["docs/new-guide.md"] = "Add `io.github.kmpfacelink.voice` to your app."
        self.assertViolation("docs/new-guide.md references it but is not on its inbound-reference")

    def test_framework_name_reference_is_detected(self) -> None:
        self.files["iosApp/FaceLink/NewView.swift"] = "import KMPFaceLinkInteract\n"
        self.assertViolation("iosApp/FaceLink/NewView.swift references it")

    def test_similar_name_is_not_a_reference(self) -> None:
        self.files["docs/new-guide.md"] = "kmp-facelink-actionsfoo and io.github.kmpfacelink.voicex"
        self.assertEqual([], self.violations())

    def test_excluded_history_is_not_scanned(self) -> None:
        self.files["docs/research/new-note.md"] = "kmp-facelink-voice"
        self.assertEqual([], self.violations())

    def test_stale_checklist_entry_fails(self) -> None:
        self.files["docs/on-device-llm.md"] = "Moved."
        self.assertViolation("inbound reference 'docs/on-device-llm.md' no longer references it")

    def test_unknown_surface_fails(self) -> None:
        self.project(":kmp-facelink-llm")["removal"]["inboundReferences"][0]["surface"] = "misc"
        self.assertViolation("unknown surface 'misc'")

    # Migration guide ---------------------------------------------------------------------------

    def test_migration_table_classification_drift_fails(self) -> None:
        self.src[MODULE.MIGRATION_DOC] = self.src[MODULE.MIGRATION_DOC].replace(
            "| `:kmp-facelink-vts` | `tracking-adjacent` |",
            "| `:kmp-facelink-vts` | `out-of-scope-candidate` |",
        )
        self.assertViolation(":kmp-facelink-vts is `out-of-scope-candidate` in the table")

    def test_migration_table_missing_row_fails(self) -> None:
        self.src[MODULE.MIGRATION_DOC] = "\n".join(
            line for line in self.src[MODULE.MIGRATION_DOC].split("\n")
            if not line.startswith("| `:captureApp` |")
        )
        self.assertViolation("classification table: inventory expects [':captureApp']")

    def test_migration_doc_missing_contract_fails(self) -> None:
        self.src[MODULE.MIGRATION_DOC] = self.src[MODULE.MIGRATION_DOC].replace(
            "`unity-android-facade`", "unity facade"
        )
        self.assertViolation("protected contract `unity-android-facade` is not listed")

    # Protected contracts ---------------------------------------------------------------------

    def test_missing_contract_source_fails(self) -> None:
        del self.files[
            "kmp-facelink-avatar/src/commonMain/kotlin/io/github/kmpfacelink/avatar/VrmVisemeMappings.kt"
        ]
        self.assertViolation("'avatar-static-mouth-mappings': source")

    def test_unknown_contract_reference_fails(self) -> None:
        self.project(":kmp-facelink")["protectedContracts"].append("nonexistent")
        self.assertViolation("unknown protected contract 'nonexistent'")

    def test_orphan_contract_fails(self) -> None:
        self.project(":kmp-facelink-avatar")["protectedContracts"] = []
        self.assertViolation("'avatar-static-mouth-mappings' is not referenced by any entry")


if __name__ == "__main__":
    unittest.main()
