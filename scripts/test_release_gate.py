import contextlib
import copy
import io
import json
import os
import pathlib
import sys
import unittest
import urllib.error
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import release_gate as rg  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
FIXTURES = pathlib.Path(__file__).resolve().parent / "fixtures" / "release_gate"
SHA = "36fa2bb341438d8b85ac69ceb15294fcb0b74b0c"
OTHER_SHA = "c6c72e1b400a626b29295321b7670c9c7f1a5c8f"
REQUIRED = [
    "Lint (detekt)",
    "Rust core and Kotlin/Rust parity",
    "API compatibility",
    "Test",
    "Face tracking foundation contracts",
    "Coverage",
    "Build",
]


def load(name):
    return json.loads((FIXTURES / name).read_text())


def identical():
    return {"status": "identical", "ahead_by": 0, "base_commit": {"sha": SHA}, "commits": [], "files": []}


def metadata_ahead():
    payload = load("compare_metadata_ahead.json")
    payload["base_commit"]["sha"] = SHA
    return payload


class Scenario:
    """Mutable copies of the recorded API payloads for one gate evaluation."""

    def __init__(self):
        self.runs = load("workflow_runs.json")
        self.checks = load("check_runs_rerun.json")
        self.compare = identical()

    def push_run(self):
        return next(run for run in self.runs["workflow_runs"] if run["event"] == "push")

    def latest(self, name):
        return max(
            (check for check in self.checks["check_runs"] if check["name"] == name),
            key=lambda check: check["id"],
        )

    def decide(self, sha=SHA, required=REQUIRED, ref=None):
        run, notes = rg.select_run(self.runs, sha, "master", rg.DEFAULT_WORKFLOW)
        decision = rg.decide(sha, required, run, self.checks, self.compare, "master", ref)
        decision.notes = notes + decision.notes
        return decision


class RequiredJobsTest(unittest.TestCase):
    def test_reads_job_names_from_the_real_ci_workflow(self):
        names = rg.required_jobs_from_workflow((ROOT / ".github/workflows/ci.yml").read_text())

        self.assertEqual(REQUIRED, names)

    def test_matches_a_full_yaml_parse_when_pyyaml_is_available(self):
        try:
            import yaml
        except ImportError:
            self.skipTest("PyYAML not installed")
        workflow = yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())
        expected = [job.get("name", job_id) for job_id, job in workflow["jobs"].items()]

        self.assertEqual(expected, rg.required_jobs_from_workflow((ROOT / ".github/workflows/ci.yml").read_text()))

    def test_job_id_is_used_when_name_is_absent_and_quotes_are_stripped(self):
        text = "on: push\njobs:\n  lint:\n    runs-on: x\n  test:\n    name: \"Unit tests\" # c\n    steps: []\nenv:\n  A: b\n"

        self.assertEqual(["lint", "Unit tests"], rg.required_jobs_from_workflow(text))

    def test_rejects_names_that_cannot_be_known_statically(self):
        for text, message in (
            ("jobs:\n  build:\n    strategy:\n      matrix: {}\n", "matrix"),
            ("jobs:\n  build:\n    name: Build ${{ matrix.os }}\n", "expression"),
            ("jobs:\n  a:\n    name: Same\n  b:\n    name: Same\n", "duplicate"),
            ("jobs:\n  a:\n    name: >-\n      folded\n", "unsupported"),
            ("on: push\n", "no top-level"),
            ("jobs:\n", "no jobs"),
        ):
            with self.subTest(message=message):
                with self.assertRaisesRegex(rg.GateError, message):
                    rg.required_jobs_from_workflow(text)


class DecisionTest(unittest.TestCase):
    def setUp(self):
        self.scenario = Scenario()

    def test_passes_when_every_required_check_of_the_latest_attempt_succeeded(self):
        decision = self.scenario.decide()

        self.assertEqual(rg.PASS, decision.state, decision.reasons)
        self.assertIn("superseded Face tracking foundation contracts check run 144174996330", decision.notes)
        self.assertIn("ignored run 47083000001 (event pull_request)", decision.notes)
        self.assertEqual("https://github.com/rioX432/KMP-FaceLink/actions/runs/47083979363", decision.run_url)

    def test_passes_when_master_is_ahead_only_by_package_swift_metadata(self):
        self.scenario.compare = metadata_ahead()

        decision = self.scenario.decide()

        self.assertEqual(rg.PASS, decision.state, decision.reasons)
        self.assertIn("master is ahead of " + SHA + " only by 1 Package.swift metadata commit(s)", decision.notes)

    def test_wrong_sha_has_no_run_and_cannot_borrow_another_commits_result(self):
        self.scenario.compare["base_commit"]["sha"] = OTHER_SHA

        decision = self.scenario.decide(sha=OTHER_SHA)

        self.assertEqual(rg.PENDING, decision.state)
        self.assertIn("no CI push run", decision.reasons[0])

    def test_malformed_sha_fails(self):
        for sha in ("36fa2bb", SHA.upper(), "", SHA + "0"):
            with self.subTest(sha=sha):
                self.assertEqual(rg.FAIL, self.scenario.decide(sha=sha).state)

    def test_compare_for_another_base_fails(self):
        self.scenario.compare["base_commit"]["sha"] = OTHER_SHA

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("does not match", decision.reasons[0])

    def test_non_master_ref_fails(self):
        decision = self.scenario.decide(ref="refs/heads/feature")

        self.assertEqual(rg.FAIL, decision.state)

    def test_master_ref_is_accepted(self):
        self.assertEqual(rg.PASS, self.scenario.decide(ref="refs/heads/master").state)

    def test_missing_required_check_fails(self):
        decision = self.scenario.decide(required=REQUIRED + ["Instrumented tests"])

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("required check 'Instrumented tests' is missing", decision.reasons[0])

    def test_no_required_checks_fails(self):
        self.assertEqual(rg.FAIL, self.scenario.decide(required=[]).state)

    def test_non_success_conclusions_fail_closed(self):
        for conclusion in ("failure", "skipped", "cancelled", "neutral", "timed_out",
                           "action_required", "stale", "startup_failure", None):
            with self.subTest(conclusion=conclusion):
                scenario = Scenario()
                scenario.latest("Test")["conclusion"] = conclusion

                decision = scenario.decide()

                self.assertEqual(rg.FAIL, decision.state)
                self.assertIn(f"required check 'Test' concluded {conclusion}", decision.reasons)

    def test_incomplete_check_in_completed_run_fails(self):
        self.scenario.latest("Build")["status"] = "in_progress"

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)

    def test_stale_success_does_not_hide_a_newer_failed_attempt(self):
        # A newer attempt of the same job failed; the older success must not count.
        newer = copy.deepcopy(self.scenario.latest("Coverage"))
        newer["id"] += 1
        newer["conclusion"] = "failure"
        self.scenario.checks["check_runs"].append(newer)

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("required check 'Coverage' concluded failure", decision.reasons)

    def test_checks_from_another_suite_are_not_counted(self):
        # The same job name in the publish workflow's suite must not satisfy a CI requirement.
        for check in self.scenario.checks["check_runs"]:
            if check["name"] == "Build":
                check["check_suite"]["id"] = 127336496915

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("required check 'Build' is missing", decision.reasons[0])

    def test_check_runs_for_another_sha_are_ignored(self):
        self.scenario.latest("Lint (detekt)")["head_sha"] = OTHER_SHA

        decision = self.scenario.decide()

        # The older attempt-1 success of the same job is still bound to this SHA and suite.
        self.assertEqual(rg.PASS, decision.state)
        self.assertTrue(any("ignored check run" in note for note in decision.notes))

    def test_in_progress_run_is_pending_even_with_an_old_cancelled_attempt(self):
        run = self.scenario.push_run()
        run["status"] = "in_progress"
        run["conclusion"] = None

        decision = self.scenario.decide()

        self.assertEqual(rg.PENDING, decision.state)

    def test_failed_run_conclusion_fails(self):
        self.scenario.push_run()["conclusion"] = "failure"

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)

    def test_retried_workflow_uses_newest_push_run(self):
        older = copy.deepcopy(self.scenario.push_run())
        older["id"] -= 10
        older["conclusion"] = "failure"
        self.scenario.runs["workflow_runs"].append(older)

        decision = self.scenario.decide()

        self.assertEqual(rg.PASS, decision.state)
        self.assertIn(f"ignored run {older['id']} (superseded by run 47083979363)", decision.notes)

    def test_newer_failed_push_run_supersedes_older_success(self):
        newer = copy.deepcopy(self.scenario.push_run())
        newer["id"] += 10
        newer["check_suite_id"] = 999
        newer["conclusion"] = "failure"
        self.scenario.runs["workflow_runs"].append(newer)

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)

    def test_pull_request_run_alone_is_not_accepted(self):
        self.scenario.runs["workflow_runs"] = [
            run for run in self.scenario.runs["workflow_runs"] if run["event"] != "push"
        ]

        self.assertEqual(rg.PENDING, self.scenario.decide().state)

    def test_moved_master_with_source_changes_fails(self):
        moved = metadata_ahead()
        moved["commits"].append({"sha": "f" * 40, "commit": {"message": "Merge pull request #1 from x/y"}})
        moved["ahead_by"] = 2
        moved["files"].append({"filename": "kmp-facelink/src/commonMain/kotlin/A.kt", "status": "modified"})
        self.scenario.compare = moved

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("with source changes", decision.reasons[0])

    def test_metadata_message_without_package_swift_only_diff_fails(self):
        moved = metadata_ahead()
        moved["files"].append({"filename": "build.gradle.kts", "status": "modified"})
        self.scenario.compare = moved

        self.assertEqual(rg.FAIL, self.scenario.decide().state)

    def test_package_swift_change_by_a_non_metadata_commit_fails(self):
        moved = metadata_ahead()
        moved["commits"][0]["commit"]["message"] = "Edit Package.swift by hand"
        self.scenario.compare = moved

        self.assertEqual(rg.FAIL, self.scenario.decide().state)

    def test_truncated_compare_commit_list_fails(self):
        moved = metadata_ahead()
        moved["ahead_by"] = 300
        self.scenario.compare = moved

        self.assertEqual(rg.FAIL, self.scenario.decide().state)

    def test_sha_not_on_master_fails(self):
        for status in ("behind", "diverged", None):
            with self.subTest(status=status):
                self.scenario.compare = dict(identical(), status=status)

                self.assertEqual(rg.FAIL, self.scenario.decide().state)


class FakeClient:
    def __init__(self, scenario, run_states):
        self.scenario = scenario
        self.run_states = list(run_states)
        self.check_run_calls = 0

    def compare(self, sha, branch):
        return self.scenario.compare

    def workflow_runs(self, workflow_path, sha, branch):
        status = self.run_states.pop(0) if len(self.run_states) > 1 else self.run_states[0]
        run = self.scenario.push_run()
        run["status"] = status
        run["conclusion"] = "success" if status == "completed" else None
        return self.scenario.runs

    def check_runs(self, check_suite_id):
        self.check_run_calls += 1
        return self.scenario.checks


class FakeClock:
    def __init__(self):
        self.now = 0.0
        self.sleeps = []

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds


class WaitTest(unittest.TestCase):
    def wait(self, evaluate, timeout=600, poll=60):
        clock = FakeClock()
        decision = rg.wait_for_decision(evaluate, timeout, poll, clock=clock, sleep=clock.sleep, log=lambda _: None)
        return decision, clock

    def test_polls_until_concurrent_ci_run_completes(self):
        client = FakeClient(Scenario(), ["queued", "in_progress", "completed"])

        decision, clock = self.wait(
            lambda: rg.evaluate_once(client, SHA, REQUIRED, "master", rg.DEFAULT_WORKFLOW, "refs/heads/master")
        )

        self.assertEqual(rg.PASS, decision.state, decision.reasons)
        self.assertEqual([60, 60], clock.sleeps)
        self.assertEqual(1, client.check_run_calls)

    def test_pending_past_the_deadline_fails_closed(self):
        client = FakeClient(Scenario(), ["in_progress"])

        decision, clock = self.wait(
            lambda: rg.evaluate_once(client, SHA, REQUIRED, "master", rg.DEFAULT_WORKFLOW, None),
            timeout=150,
        )

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("timed out after 150s waiting for CI", decision.reasons)
        self.assertEqual([60, 60], clock.sleeps)

    def test_zero_timeout_evaluates_once(self):
        decision, clock = self.wait(lambda: rg.Decision(rg.PENDING, ["x"]), timeout=0)

        self.assertEqual(rg.FAIL, decision.state)
        self.assertEqual([], clock.sleeps)

    def test_fatal_http_errors_fail_immediately(self):
        def evaluate():
            raise urllib.error.HTTPError("https://api.github.com", 403, "Forbidden", {}, None)

        decision, clock = self.wait(evaluate)

        self.assertEqual(rg.FAIL, decision.state)
        self.assertEqual([], clock.sleeps)

    def test_transient_http_errors_are_retried(self):
        calls = []

        def evaluate():
            calls.append(1)
            if len(calls) == 1:
                raise urllib.error.HTTPError("https://api.github.com", 502, "Bad Gateway", {}, None)
            return rg.Decision(rg.PASS, ["ok"])

        decision, clock = self.wait(evaluate)

        self.assertEqual(rg.PASS, decision.state)
        self.assertEqual([60], clock.sleeps)


class OutputTest(unittest.TestCase):
    def test_markdown_names_commit_decision_and_checks(self):
        decision = rg.Decision(rg.FAIL, ["required check 'Test' concluded skipped"], ["note"], "https://x/run")

        markdown = rg.render_markdown(SHA, ["Test"], decision)

        self.assertIn(f"- Commit: `{SHA}`", markdown)
        self.assertIn("- Decision: **FAIL**", markdown)
        self.assertIn("- required check 'Test' concluded skipped", markdown)

    def test_main_requires_a_token(self):
        environment = {k: v for k, v in os.environ.items() if k not in ("GH_TOKEN", "GITHUB_TOKEN")}
        with mock.patch.dict(os.environ, environment, clear=True):
            with contextlib.redirect_stderr(io.StringIO()):
                status = rg.main(["--sha", SHA, "--repo", "o/r"])

        self.assertEqual(1, status)

    def test_next_link_parsing(self):
        header = '<https://api.github.com/x?page=2>; rel="next", <https://api.github.com/x?page=5>; rel="last"'

        self.assertEqual("https://api.github.com/x?page=2", rg._next_link(header))
        self.assertIsNone(rg._next_link('<https://api.github.com/x?page=1>; rel="prev"'))
        self.assertIsNone(rg._next_link(None))


if __name__ == "__main__":
    unittest.main()
