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
METADATA_SHA = "28575e947ab85809a1d12000942f9d5899f9b96e"
TAG_REF = "refs/tags/release/v0.4.0"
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

    def decide(self, sha=SHA, required=REQUIRED, ref=None, ci_sha=None, ref_sha=None):
        run, notes = rg.select_run(self.runs, ci_sha or sha, "master", rg.DEFAULT_WORKFLOW)
        decision = rg.decide(sha, required, run, self.checks, self.compare, "master", ref, ci_sha, ref_sha)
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

    def test_passes_when_the_commit_is_on_master_history_behind_the_head(self):
        self.scenario.compare = metadata_ahead()

        decision = self.scenario.decide()

        self.assertEqual(rg.PASS, decision.state, decision.reasons)
        self.assertIn("master is 1 commit(s) ahead of " + SHA, decision.notes)

    def test_passes_when_master_moved_on_with_source_changes(self):
        # A release-request tag names an explicit commit; later merges do not invalidate it.
        moved = metadata_ahead()
        moved["commits"].append({"sha": "f" * 40, "commit": {"message": "Merge pull request #1 from x/y"}})
        moved["ahead_by"] = 2
        moved["files"].append({"filename": "kmp-facelink/src/commonMain/kotlin/A.kt", "status": "modified"})
        self.scenario.compare = moved

        self.assertEqual(rg.PASS, self.scenario.decide().state)

    def test_commit_behind_master_without_a_push_run_fails_at_once(self):
        # Push runs exist only for pushed tip commits, so none can appear later for this commit.
        self.scenario.compare = metadata_ahead()
        self.scenario.runs["workflow_runs"] = []

        decision = self.scenario.decide()

        self.assertEqual(rg.FAIL, decision.state)
        self.assertIn("has moved past it", decision.reasons[0])

    def test_metadata_commit_is_gated_on_its_parents_ci_run(self):
        # Ancestry is checked for the released commit, CI for its parent.
        self.scenario.compare["base_commit"]["sha"] = METADATA_SHA

        decision = self.scenario.decide(sha=METADATA_SHA, ci_sha=SHA, ref=TAG_REF, ref_sha=METADATA_SHA)

        self.assertEqual(rg.PASS, decision.state, decision.reasons)
        self.assertIn(f"all {len(REQUIRED)} required checks succeeded for {SHA}", decision.reasons)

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

    def test_release_tag_ref_pointing_at_the_commit_is_accepted(self):
        self.assertEqual(rg.PASS, self.scenario.decide(ref=TAG_REF, ref_sha=SHA).state)

    def test_release_tag_ref_that_moved_fails(self):
        for ref_sha in (OTHER_SHA, None):
            with self.subTest(ref_sha=ref_sha):
                decision = self.scenario.decide(ref=TAG_REF, ref_sha=ref_sha)

                self.assertEqual(rg.FAIL, decision.state)
                self.assertIn("not at the gated commit", decision.reasons[0])

    def test_other_tag_refs_fail(self):
        for ref in ("refs/tags/v0.4.0", "refs/tags/release/v0.4", "refs/tags/release/v0.04.0",
                    "refs/tags/release/v0.4.0-rc1", "refs/heads/release/v0.4.0"):
            with self.subTest(ref=ref):
                self.assertEqual(rg.FAIL, self.scenario.decide(ref=ref, ref_sha=SHA).state)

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

    def test_sha_not_on_master_fails(self):
        for status in ("behind", "diverged", None):
            with self.subTest(status=status):
                self.scenario.compare = dict(identical(), status=status)

                self.assertEqual(rg.FAIL, self.scenario.decide().state)


class ResolveCiShaTest(unittest.TestCase):
    def commits(self, *payloads):
        by_sha = {payload["sha"]: payload for payload in payloads}
        return lambda sha: by_sha[sha]

    def test_ordinary_commit_is_its_own_ci_commit(self):
        merge = load("commit_merge.json")

        self.assertEqual((OTHER_SHA, []), rg.resolve_ci_sha(self.commits(merge), OTHER_SHA))

    def test_release_metadata_commit_uses_its_parent(self):
        ci_sha, notes = rg.resolve_ci_sha(self.commits(load("commit_metadata.json"), load("commit_merge.json")), METADATA_SHA)

        self.assertEqual(OTHER_SHA, ci_sha)
        self.assertIn("release-metadata commit", notes[0])

    def test_lookalike_metadata_commits_are_not_skipped(self):
        for mutate in (
            lambda c: c["commit"].update(message="Edit Package.swift by hand"),
            lambda c: c["files"].append({"filename": "build.gradle.kts", "status": "modified"}),
            lambda c: c.update(files=[]),
            lambda c: c["parents"].append({"sha": SHA}),
        ):
            with self.subTest(mutate=mutate):
                commit = load("commit_metadata.json")
                mutate(commit)

                self.assertEqual(METADATA_SHA, rg.resolve_ci_sha(self.commits(commit), METADATA_SHA)[0])

    def test_unbounded_metadata_chain_fails(self):
        commit = load("commit_metadata.json")
        commit["parents"] = [{"sha": METADATA_SHA}]

        with self.assertRaisesRegex(rg.GateError, "consecutive release-metadata"):
            rg.resolve_ci_sha(self.commits(commit), METADATA_SHA)

    def test_mismatched_lookup_fails(self):
        with self.assertRaisesRegex(rg.GateError, "returned"):
            rg.resolve_ci_sha(lambda sha: load("commit_merge.json"), SHA)


class PeelTagTest(unittest.TestCase):
    def test_lightweight_tag_points_at_its_commit(self):
        self.assertEqual(METADATA_SHA, rg.peel_tag(load("ref_lightweight_tag.json"), lambda sha: self.fail(sha)))

    def test_annotated_tag_is_peeled(self):
        ref = load("ref_lightweight_tag.json")
        ref["object"] = {"type": "tag", "sha": "a" * 40}
        tags = {"a" * 40: {"object": {"type": "commit", "sha": SHA}}}

        self.assertEqual(SHA, rg.peel_tag(ref, tags.__getitem__))

    def test_tag_of_a_non_commit_fails(self):
        ref = load("ref_lightweight_tag.json")
        ref["object"] = {"type": "tree", "sha": "b" * 40}

        with self.assertRaisesRegex(rg.GateError, "not a commit"):
            rg.peel_tag(ref, lambda sha: {})


class FakeClient:
    def __init__(self, scenario, run_states):
        self.scenario = scenario
        self.run_states = list(run_states)
        self.tag_sha = SHA
        self.check_run_calls = 0

    def compare(self, sha, branch):
        return self.scenario.compare

    def commit(self, sha):
        return {"sha": sha, "commit": {"message": "Merge pull request #1 from x/y"}, "parents": [], "files": []}

    def tag_commit(self, ref):
        return self.tag_sha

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

    def test_tag_run_passes_when_the_tag_points_at_the_commit(self):
        client = FakeClient(Scenario(), ["completed"])

        decision, _ = self.wait(lambda: rg.evaluate_once(client, SHA, REQUIRED, "master", rg.DEFAULT_WORKFLOW, TAG_REF))

        self.assertEqual(rg.PASS, decision.state, decision.reasons)

    def test_tag_run_fails_when_the_tag_was_moved(self):
        client = FakeClient(Scenario(), ["completed"])
        client.tag_sha = OTHER_SHA

        decision, clock = self.wait(
            lambda: rg.evaluate_once(client, SHA, REQUIRED, "master", rg.DEFAULT_WORKFLOW, TAG_REF)
        )

        self.assertEqual(rg.FAIL, decision.state)
        self.assertEqual([], clock.sleeps)

    def test_gate_errors_fail_without_retrying(self):
        def evaluate():
            raise rg.GateError("tag points at a tree object, not a commit")

        decision, clock = self.wait(evaluate)

        self.assertEqual(rg.FAIL, decision.state)
        self.assertEqual([], clock.sleeps)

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
