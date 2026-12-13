#!/usr/bin/env python3
"""Summarize Kover (JaCoCo-format) XML coverage reports and JUnit XML test results for CI.

Coverage is read structurally: only the counters that are direct children of the report's root
`<report>` element are used. Package, class, method and source-file counters are nested copies of
the same data and are ignored, so nothing is double counted. Each metric (LINE, BRANCH, ...) is
reported separately. Modules are aggregated by summing covered and missed counts for one metric;
percentages are never averaged.

Missing, empty and malformed reports are errors: the script still writes the summary it could
build, lists every error, and exits non-zero (fail closed).

Usage example (CI):
    summarize_coverage.py --root . --expect-module kmp-facelink --metric LINE --metric BRANCH \
        --junit-glob '**/build/test-results/**/TEST-*.xml' \
        --scope 'Host-side JVM/Android unit tests run by koverXmlReport' \
        --markdown-out "$GITHUB_STEP_SUMMARY" --json-out build/coverage-summary/summary.json
"""

from __future__ import annotations

import argparse
import json
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_REPORT_GLOB = "**/build/reports/kover/report.xml"
DEFAULT_METRICS = ("LINE", "BRANCH")
# Counter types defined by the JaCoCo report DTD, which Kover's XML report follows.
KNOWN_METRICS = ("INSTRUCTION", "BRANCH", "LINE", "COMPLEXITY", "METHOD", "CLASS")
ROOT_MODULE = "<root>"
PERCENT_SCALE = 1000  # one decimal place


class InputError(Exception):
    """A report that cannot be trusted (malformed, empty, or with invalid counters)."""


@dataclass(frozen=True)
class Counter:
    covered: int
    missed: int

    @property
    def total(self) -> int:
        return self.covered + self.missed

    def __add__(self, other: "Counter") -> "Counter":
        return Counter(self.covered + other.covered, self.missed + other.missed)


ZERO = Counter(0, 0)


@dataclass(frozen=True)
class TestCounts:
    tests: int
    skipped: int
    failed: int

    @property
    def executed(self) -> int:
        return self.tests - self.skipped

    def __add__(self, other: "TestCounts") -> "TestCounts":
        return TestCounts(
            self.tests + other.tests,
            self.skipped + other.skipped,
            self.failed + other.failed,
        )


NO_TESTS = TestCounts(0, 0, 0)


@dataclass
class Summary:
    metrics: list[str]
    scope: str
    coverage: dict[str, dict[str, Counter]] = field(default_factory=dict)
    tests: dict[str, TestCounts] = field(default_factory=dict)
    junit_requested: bool = False
    errors: list[str] = field(default_factory=list)

    def coverage_total(self, metric: str) -> Counter:
        total = ZERO
        for counters in self.coverage.values():
            total = total + counters.get(metric, ZERO)
        return total

    def tests_total(self) -> TestCounts:
        total = NO_TESTS
        for counts in self.tests.values():
            total = total + counts
        return total


def module_name(path: Path, root: Path) -> str:
    """Derive the Gradle module directory from a path below `<module>/build/...`."""
    parts = path.resolve().relative_to(root.resolve()).parts
    if "build" not in parts:
        raise InputError(f"{path}: not below a Gradle build directory")
    index = parts.index("build")
    return "/".join(parts[:index]) if index else ROOT_MODULE


def _non_negative_int(element: ET.Element, attribute: str, source: str) -> int:
    raw = element.get(attribute)
    if raw is None:
        raise InputError(f"{source}: <{element.tag}> is missing the '{attribute}' attribute")
    try:
        value = int(raw)
    except ValueError as error:
        raise InputError(f"{source}: '{attribute}' is not an integer: {raw!r}") from error
    if value < 0:
        raise InputError(f"{source}: '{attribute}' is negative: {value}")
    return value


def _optional_int(element: ET.Element, attribute: str, source: str) -> int:
    if element.get(attribute) in (None, ""):
        return 0
    return _non_negative_int(element, attribute, source)


def report_counters(xml_text: str, source: str) -> dict[str, Counter]:
    """Return the report-level counters of one Kover/JaCoCo XML report, keyed by type."""
    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError as error:
        raise InputError(f"{source}: malformed XML ({error})") from error
    if root.tag != "report":
        raise InputError(f"{source}: root element is <{root.tag}>, expected <report>")
    counters: dict[str, Counter] = {}
    # Direct children only: nested package/class/method/sourcefile counters repeat the same data.
    for element in root.findall("counter"):
        kind = element.get("type")
        if not kind:
            raise InputError(f"{source}: report-level <counter> without a type")
        if kind in counters:
            raise InputError(f"{source}: duplicate report-level {kind} counter")
        counters[kind] = Counter(
            covered=_non_negative_int(element, "covered", source),
            missed=_non_negative_int(element, "missed", source),
        )
    if not counters:
        raise InputError(f"{source}: empty report (no report-level counters)")
    return counters


def junit_counts(xml_text: str, source: str) -> TestCounts:
    """Return test counts from one JUnit XML file (<testsuite> or <testsuites> root)."""
    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError as error:
        raise InputError(f"{source}: malformed XML ({error})") from error
    if root.tag == "testsuite":
        suites = [root]
    elif root.tag == "testsuites":
        # The <testsuites> attributes, when present, are an aggregate of its children.
        suites = root.findall("testsuite")
    else:
        raise InputError(f"{source}: root element is <{root.tag}>, expected <testsuite(s)>")
    total = NO_TESTS
    for suite in suites:
        tests = _non_negative_int(suite, "tests", source)
        skipped = _optional_int(suite, "skipped", source)
        failures = _optional_int(suite, "failures", source)
        errors = _optional_int(suite, "errors", source)
        if skipped + failures + errors > tests:
            raise InputError(f"{source}: inconsistent test counts in <testsuite>")
        total = total + TestCounts(tests=tests, skipped=skipped, failed=failures + errors)
    return total


def _read(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise InputError(f"{path}: cannot read ({error})") from error


def collect(
    root: Path,
    report_glob: str,
    expected_modules: list[str],
    metrics: list[str],
    junit_globs: list[str],
    scope: str,
) -> Summary:
    summary = Summary(metrics=metrics, scope=scope, junit_requested=bool(junit_globs))

    rejected_modules: set[str] = set()
    for path in sorted(root.glob(report_glob)):
        try:
            module = module_name(path, root)
        except InputError as error:
            summary.errors.append(str(error))
            continue
        try:
            counters = report_counters(_read(path), str(path.relative_to(root)))
        except InputError as error:
            summary.errors.append(str(error))
            rejected_modules.add(module)
            continue
        if module in summary.coverage:
            summary.errors.append(f"{module}: more than one coverage report matched")
            continue
        summary.coverage[module] = counters

    for module in expected_modules:
        if module not in summary.coverage and module not in rejected_modules:
            summary.errors.append(f"{module}: coverage report missing")

    if junit_globs:
        files = sorted({path for pattern in junit_globs for path in root.glob(pattern)})
        if not files:
            summary.errors.append("no JUnit XML results matched " + ", ".join(junit_globs))
        for path in files:
            try:
                module = module_name(path, root)
                counts = junit_counts(_read(path), str(path.relative_to(root)))
            except InputError as error:
                summary.errors.append(str(error))
                continue
            summary.tests[module] = summary.tests.get(module, NO_TESTS) + counts
        for module, counts in sorted(summary.tests.items()):
            if counts.failed:
                summary.errors.append(f"{module}: {counts.failed} failed test(s) in JUnit results")

    return summary


def format_ratio(counter: Counter) -> str:
    """Format covered/total, rounding the percentage down so coverage is never overstated."""
    if counter.total == 0:
        return "n/a (0/0)"
    scaled = counter.covered * PERCENT_SCALE // counter.total
    return f"{scaled // 10}.{scaled % 10}% ({counter.covered}/{counter.total})"


def render_markdown(summary: Summary) -> str:
    metrics = summary.metrics
    lines = [
        "## Coverage Report",
        "",
        f"Scope: {summary.scope}",
        "",
        "Metrics: report-level "
        + " and ".join(metrics)
        + " counters, covered / (covered + missed). Totals sum module counts; "
        "percentages are not averaged.",
        "",
        "| Module | " + " | ".join(metrics) + " |",
        "|--------|" + "|".join("-" * (len(metric) + 2) for metric in metrics) + "|",
    ]
    for module, counters in sorted(summary.coverage.items()):
        cells = [format_ratio(counters.get(metric, ZERO)) for metric in metrics]
        lines.append(f"| `{module}` | " + " | ".join(cells) + " |")
    total_cells = [format_ratio(summary.coverage_total(metric)) for metric in metrics]
    lines.append("| **Total** | " + " | ".join(total_cells) + " |")

    if summary.junit_requested:
        lines += [
            "",
            "### Test results (JUnit XML)",
            "",
            "| Module | Executed | Skipped | Failed |",
            "|--------|----------|---------|--------|",
        ]
        for module, counts in sorted(summary.tests.items()):
            lines.append(
                f"| `{module}` | {counts.executed} | {counts.skipped} | {counts.failed} |"
            )
        total = summary.tests_total()
        lines.append(
            f"| **Total** | {total.executed} | {total.skipped} | {total.failed} |"
        )
        missing = sorted(set(summary.coverage) - set(summary.tests))
        if missing:
            lines += ["", "No JUnit results for: " + ", ".join(f"`{m}`" for m in missing)]

    if summary.errors:
        lines += ["", "### Errors", ""]
        lines += [f"- {error}" for error in summary.errors]
    return "\n".join(lines) + "\n"


def to_json(summary: Summary) -> dict:
    def counter_json(counter: Counter) -> dict:
        return {"covered": counter.covered, "missed": counter.missed, "total": counter.total}

    payload: dict = {
        "scope": summary.scope,
        "metrics": summary.metrics,
        "modules": {
            module: {metric: counter_json(counters.get(metric, ZERO)) for metric in summary.metrics}
            for module, counters in sorted(summary.coverage.items())
        },
        "total": {metric: counter_json(summary.coverage_total(metric)) for metric in summary.metrics},
        "errors": summary.errors,
    }
    if summary.junit_requested:
        payload["tests"] = {
            module: {"executed": c.executed, "skipped": c.skipped, "failed": c.failed}
            for module, c in sorted(summary.tests.items())
        }
    return payload


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--report-glob", default=DEFAULT_REPORT_GLOB)
    parser.add_argument("--expect-module", action="append", default=[], dest="expected_modules")
    parser.add_argument("--metric", action="append", choices=KNOWN_METRICS, dest="metrics")
    parser.add_argument("--junit-glob", action="append", default=[], dest="junit_globs")
    parser.add_argument("--scope", default="Kover XML reports found under --root")
    parser.add_argument("--markdown-out", type=Path, help="file to append the Markdown summary to")
    parser.add_argument("--json-out", type=Path, help="file to write the JSON summary to")
    args = parser.parse_args(argv)
    if not args.metrics:
        args.metrics = list(DEFAULT_METRICS)
    return args


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    summary = collect(
        root=args.root,
        report_glob=args.report_glob,
        expected_modules=args.expected_modules,
        metrics=args.metrics,
        junit_globs=args.junit_globs,
        scope=args.scope,
    )
    if not summary.coverage and not summary.errors:
        summary.errors.append(f"no coverage reports matched {args.report_glob}")

    markdown = render_markdown(summary)
    sys.stdout.write(markdown)
    if args.markdown_out:
        with args.markdown_out.open("a", encoding="utf-8") as handle:
            handle.write(markdown)
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(to_json(summary), indent=2) + "\n", encoding="utf-8")
    for error in summary.errors:
        print(f"ERROR: {error}", file=sys.stderr)
    return 1 if summary.errors else 0


if __name__ == "__main__":
    sys.exit(main())
