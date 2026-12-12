import contextlib
import io
import json
import pathlib
import re
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import summarize_coverage as sc  # noqa: E402

FIXTURES = pathlib.Path(__file__).resolve().parent / "fixtures" / "coverage"
JUNIT_GLOB = "**/build/test-results/**/TEST-*.xml"


def legacy_grep_percent(xml_text):
    """The pre-#995 CI logic: sum every covered/missed attribute at every level and type."""
    covered = sum(int(v) for v in re.findall(r'covered="([0-9]*)"', xml_text))
    missed = sum(int(v) for v in re.findall(r'missed="([0-9]*)"', xml_text))
    return covered * 100 // (covered + missed)


class Tree:
    """Builds `<module>/build/...` layouts in a temporary directory from flat fixtures."""

    def __init__(self, root):
        self.root = pathlib.Path(root)

    def report(self, module, fixture):
        target = self.root / module / "build" / "reports" / "kover" / "report.xml"
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(FIXTURES / fixture, target)

    def junit(self, module, task, fixture):
        target = self.root / module / "build" / "test-results" / task / f"TEST-{fixture}"
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(FIXTURES / fixture, target)


class SummarizeCoverageTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tree = Tree(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def collect(self, expected=(), junit=False, metrics=("LINE", "BRANCH")):
        return sc.collect(
            root=self.tree.root,
            report_glob=sc.DEFAULT_REPORT_GLOB,
            expected_modules=list(expected),
            metrics=list(metrics),
            junit_globs=[JUNIT_GLOB] if junit else [],
            scope="fixture",
        )

    def valid_tree(self):
        self.tree.report("alpha", "alpha-report.xml")
        self.tree.report("libs/beta", "beta-report.xml")
        self.tree.report("gamma", "gamma-report.xml")

    def test_uses_only_report_level_counters_for_nested_report(self):
        counters = sc.report_counters((FIXTURES / "alpha-report.xml").read_text(), "alpha")

        self.assertEqual(sc.Counter(covered=30, missed=10), counters["LINE"])
        self.assertEqual(sc.Counter(covered=6, missed=2), counters["BRANCH"])
        self.assertEqual("75.0% (30/40)", sc.format_ratio(counters["LINE"]))

    def test_regression_old_grep_logic_miscounts_nested_report(self):
        text = (FIXTURES / "alpha-report.xml").read_text()

        legacy = legacy_grep_percent(text)
        line = sc.report_counters(text, "alpha")["LINE"]

        # Hand check: the old logic mixes six counter types over five nesting levels:
        # 809 covered / 1034 total = 78%. The report-level LINE counter is 30/40 = 75%.
        self.assertEqual(78, legacy)
        self.assertEqual(75, line.covered * 100 // line.total)
        self.assertNotEqual(legacy, line.covered * 100 // line.total)

    def test_aggregates_counts_not_percentages_across_uneven_modules(self):
        self.valid_tree()

        summary = self.collect(expected=["alpha", "libs/beta", "gamma"])

        self.assertEqual([], summary.errors)
        # LINE: (30 + 900 + 5) / (40 + 1000 + 10) = 935/1050 = 89.04% (mean of percentages: 71.7%).
        self.assertEqual(sc.Counter(935, 115), summary.coverage_total("LINE"))
        self.assertEqual("89.0% (935/1050)", sc.format_ratio(summary.coverage_total("LINE")))
        # BRANCH: (6 + 50 + 0) / (8 + 100 + 0) = 56/108 = 51.85%, rounded down.
        self.assertEqual("51.8% (56/108)", sc.format_ratio(summary.coverage_total("BRANCH")))

    def test_missing_metric_counter_is_zero_denominator_not_an_error(self):
        self.tree.report("gamma", "gamma-report.xml")

        summary = self.collect(expected=["gamma"])

        self.assertEqual([], summary.errors)
        self.assertEqual("n/a (0/0)", sc.format_ratio(summary.coverage_total("BRANCH")))
        self.assertEqual("50.0% (5/10)", sc.format_ratio(summary.coverage_total("LINE")))

    def test_other_counter_types_are_reported_separately(self):
        self.valid_tree()

        summary = self.collect(metrics=("INSTRUCTION", "METHOD"))

        self.assertEqual(sc.Counter(3740, 450), summary.coverage_total("INSTRUCTION"))
        self.assertEqual(sc.Counter(92, 12), summary.coverage_total("METHOD"))

    def test_missing_expected_report_fails_closed(self):
        self.tree.report("alpha", "alpha-report.xml")

        summary = self.collect(expected=["alpha", "beta"])

        self.assertEqual(["beta: coverage report missing"], summary.errors)

    def test_empty_report_fails_closed(self):
        self.tree.report("alpha", "empty-report.xml")

        summary = self.collect(expected=["alpha"])

        self.assertEqual(1, len(summary.errors))
        self.assertIn("empty report", summary.errors[0])
        self.assertNotIn("alpha", summary.coverage)

    def test_malformed_report_fails_closed_without_duplicate_missing_error(self):
        self.tree.report("alpha", "malformed-report.xml")

        summary = self.collect(expected=["alpha"])

        self.assertEqual(1, len(summary.errors))
        self.assertIn("malformed XML", summary.errors[0])

    def test_invalid_counter_values_are_rejected(self):
        for body, message in (
            ('<counter type="LINE" missed="-1" covered="2"/>', "negative"),
            ('<counter type="LINE" missed="x" covered="2"/>', "not an integer"),
            ('<counter type="LINE" covered="2"/>', "missing"),
            ('<counter type="LINE" missed="1" covered="2"/>' * 2, "duplicate"),
            ('<counter missed="1" covered="2"/>', "without a type"),
        ):
            with self.subTest(body=body):
                with self.assertRaisesRegex(sc.InputError, message):
                    sc.report_counters(f"<report name='x'>{body}</report>", "x")

    def test_wrong_root_element_is_rejected(self):
        with self.assertRaisesRegex(sc.InputError, "expected <report>"):
            sc.report_counters("<coverage/>", "x")

    def test_junit_counts_executed_skipped_and_failed_distinctly(self):
        self.valid_tree()
        self.tree.junit("alpha", "jvmTest", "alpha-junit.xml")
        self.tree.junit("libs/beta", "jvmTest", "beta-junit-a.xml")
        self.tree.junit("libs/beta", "testDebugUnitTest", "beta-junit-b.xml")

        summary = self.collect(junit=True)

        self.assertEqual([], summary.errors)
        self.assertEqual(sc.TestCounts(tests=5, skipped=1, failed=0), summary.tests["alpha"])
        self.assertEqual(sc.TestCounts(tests=13, skipped=2, failed=0), summary.tests["libs/beta"])
        total = summary.tests_total()
        self.assertEqual((15, 3, 0), (total.executed, total.skipped, total.failed))
        markdown = sc.render_markdown(summary)
        self.assertIn("| **Total** | 15 | 3 | 0 |", markdown)
        self.assertIn("No JUnit results for: `gamma`", markdown)

    def test_failed_junit_results_are_errors(self):
        self.tree.report("alpha", "alpha-report.xml")
        self.tree.junit("alpha", "jvmTest", "failed-junit.xml")

        summary = self.collect(junit=True)

        self.assertEqual(sc.TestCounts(tests=4, skipped=0, failed=2), summary.tests["alpha"])
        self.assertEqual(["alpha: 2 failed test(s) in JUnit results"], summary.errors)

    def test_requested_junit_without_results_fails_closed(self):
        self.tree.report("alpha", "alpha-report.xml")

        summary = self.collect(junit=True)

        self.assertEqual(1, len(summary.errors))
        self.assertIn("no JUnit XML results matched", summary.errors[0])

    def test_inconsistent_junit_counts_are_rejected(self):
        with self.assertRaisesRegex(sc.InputError, "inconsistent"):
            sc.junit_counts('<testsuite tests="1" skipped="1" failures="1"/>', "x")

    def test_main_writes_markdown_json_and_exit_code(self):
        self.valid_tree()
        markdown_out = self.tree.root / "summary.md"
        json_out = self.tree.root / "out" / "summary.json"

        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = sc.main([
                "--root", str(self.tree.root),
                "--expect-module", "alpha",
                "--expect-module", "missing-module",
                "--scope", "Host-side JVM tests only",
                "--markdown-out", str(markdown_out),
                "--json-out", str(json_out),
            ])

        self.assertEqual(1, status)
        markdown = markdown_out.read_text()
        self.assertIn("Scope: Host-side JVM tests only", markdown)
        self.assertIn("report-level LINE and BRANCH counters", markdown)
        self.assertIn("| `alpha` | 75.0% (30/40) | 75.0% (6/8) |", markdown)
        self.assertIn("- missing-module: coverage report missing", markdown)
        payload = json.loads(json_out.read_text())
        self.assertEqual({"covered": 935, "missed": 115, "total": 1050}, payload["total"]["LINE"])
        self.assertEqual(["missing-module: coverage report missing"], payload["errors"])

    def test_main_fails_when_nothing_matched(self):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = sc.main(["--root", str(self.tree.root)])

        self.assertEqual(1, status)

    def test_main_succeeds_for_complete_inputs(self):
        self.valid_tree()
        self.tree.junit("alpha", "jvmTest", "alpha-junit.xml")

        with contextlib.redirect_stdout(io.StringIO()):
            status = sc.main([
                "--root", str(self.tree.root),
                "--expect-module", "alpha",
                "--junit-glob", JUNIT_GLOB,
            ])

        self.assertEqual(0, status)


if __name__ == "__main__":
    unittest.main()
