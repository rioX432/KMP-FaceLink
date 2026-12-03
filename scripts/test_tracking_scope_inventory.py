"""Check that each Gradle project and public artifact has a tracking-scope entry."""

import json
import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCOPES = {"retain", "extract-recording", "retire", "internal", "sample"}


class TrackingScopeInventoryTest(unittest.TestCase):
    def setUp(self):
        inventory = ROOT / "docs/migration/tracking-scope.json"
        self.modules = json.loads(inventory.read_text(encoding="utf-8"))["modules"]

    def test_all_gradle_projects_are_classified_once(self):
        settings = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
        declarations = re.findall(r"^\s*include\s*\(([^)]*)\)", settings, re.MULTILINE)
        configured = [name for declaration in declarations for name in re.findall(r'":([^"]+)"', declaration)]
        self.assertTrue(configured)
        names = [module["name"] for module in self.modules]
        self.assertEqual(len(names), len(set(names)))
        self.assertCountEqual(configured, names)
        for module in self.modules:
            self.assertIn(module["scope"], SCOPES, module["name"])
            self.assertIs(type(module["maven"]), bool)
            if module["scope"] in {"internal", "sample"}:
                self.assertFalse(module["maven"], module["name"])
                self.assertIsNone(module["swiftProduct"], module["name"])

    def test_current_maven_projects_and_swift_products_match_inventory(self):
        build = (ROOT / "build.gradle.kts").read_text(encoding="utf-8")
        publishable = re.search(r"val publishableModules = setOf\((.*?)\n\)", build, re.DOTALL)
        self.assertIsNotNone(publishable)
        maven = re.findall(r'"([^"]+)"', publishable.group(1))
        self.assertCountEqual(maven, [module["name"] for module in self.modules if module["maven"]])

        package = (ROOT / "Package.swift").read_text(encoding="utf-8")
        products = re.findall(r'\.library\(name: "([^"]+)"', package)
        swift = [module["swiftProduct"] for module in self.modules if module["swiftProduct"] is not None]
        self.assertCountEqual(products, swift)


if __name__ == "__main__":
    unittest.main()
