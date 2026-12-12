#!/usr/bin/env python3
"""Release gate: allow publication only for an exact commit whose CI checks all succeeded.

The gate answers one question for one 40-character commit SHA: did the CI workflow's push run on
the release branch finish with every required job concluding `success`, and is that SHA still the
release branch head? Anything else fails closed: a missing run or job, a failed, skipped,
cancelled, neutral, timed_out or otherwise non-success conclusion, a run that never finishes
within the wait budget, or a branch head that moved on to other source.

Inputs come from the GitHub REST API:
  * GET /repos/{repo}/actions/workflows/{workflow}/runs?head_sha=...   (workflow runs)
  * GET /repos/{repo}/check-suites/{check_suite_id}/check-runs?filter=all   (check runs)
  * GET /repos/{repo}/compare/{sha}...{branch}   (is the SHA still the branch head?)

Binding rules:
  * Only `push` runs of the CI workflow file on the release branch count. A `pull_request` run can
    carry the same head SHA while having tested a different merge commit.
  * Check runs are bound to the selected run through its `check_suite_id`; a re-run keeps the
    suite, so for each job name only the newest check run (highest id) counts and older attempts
    are reported as superseded.
  * Required job names are read from the CI workflow file at the gated commit.
  * The branch may be ahead of the SHA only by release-metadata commits that change nothing but
    Package.swift (the publish workflow's own `Update Package.swift for v... [skip ci]` commits).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

PASS = "pass"
FAIL = "fail"
PENDING = "pending"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
METADATA_FILES = frozenset({"Package.swift"})
METADATA_MESSAGE = re.compile(r"^Update Package\.swift for v\S+ \[skip ci\]")
DEFAULT_WORKFLOW = ".github/workflows/ci.yml"
DEFAULT_BRANCH = "master"
DEFAULT_API_URL = "https://api.github.com"
PAGE_SIZE = 100
MAX_LISTED_FILES = 10
FATAL_HTTP_STATUSES = frozenset({401, 403, 404, 422})

_JOB_ID = re.compile(r"^  ([A-Za-z0-9_-]+):\s*(#.*)?$")
_JOB_KEY = re.compile(r"^    ([A-Za-z0-9_-]+):(.*)$")


class GateError(Exception):
    """Inputs that cannot be evaluated safely."""


@dataclass
class Decision:
    state: str
    reasons: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)
    run_url: str | None = None

    def to_json(self) -> dict:
        return {
            "state": self.state,
            "reasons": self.reasons,
            "notes": self.notes,
            "run_url": self.run_url,
        }


def _scalar(raw: str) -> str:
    value = raw.strip()
    if value[:1] in (">", "|", "&", "*", "[", "{"):
        raise GateError(f"unsupported YAML construct in job name: {raw!r}")
    if value[:1] in ("'", '"'):
        quote = value[0]
        end = value.find(quote, 1)
        if end < 0:
            raise GateError(f"unterminated quoted value: {raw!r}")
        return value[1:end]
    return re.sub(r"\s+#.*$", "", value)


def required_jobs_from_workflow(text: str) -> list[str]:
    """Return the check names of every job in a workflow file (job `name:`, else the job id).

    This is a deliberately small reader for the block-style layout used in this repository. It
    rejects constructs whose check names cannot be known statically (matrix strategies and
    expressions in names) instead of guessing.
    """
    lines = text.splitlines()
    try:
        start = next(i for i, line in enumerate(lines) if re.match(r"^jobs:\s*(#.*)?$", line))
    except StopIteration as error:
        raise GateError("workflow has no top-level 'jobs:' block") from error

    jobs: list[tuple[str, dict[str, str]]] = []
    for line in lines[start + 1:]:
        if line and not line[0].isspace() and not line.startswith("#"):
            break  # next top-level key
        job = _JOB_ID.match(line)
        if job:
            jobs.append((job.group(1), {}))
            continue
        key = _JOB_KEY.match(line)
        if key and jobs:
            jobs[-1][1][key.group(1)] = key.group(2)

    if not jobs:
        raise GateError("workflow 'jobs:' block declares no jobs")
    names: list[str] = []
    for job_id, keys in jobs:
        if "strategy" in keys:
            raise GateError(f"job '{job_id}' uses a strategy; matrix check names are not supported")
        name = _scalar(keys["name"]) if keys.get("name", "").strip() else job_id
        if "${{" in name:
            raise GateError(f"job '{job_id}' has an expression in its name")
        if name in names:
            raise GateError(f"duplicate check name '{name}'")
        names.append(name)
    return names


def select_run(runs_payload: dict, sha: str, branch: str, workflow_path: str) -> tuple[dict | None, list[str]]:
    """Pick the newest CI push run for `sha` on `branch`; report every run that was ignored."""
    notes: list[str] = []
    candidates = []
    for run in runs_payload.get("workflow_runs", []):
        reason = None
        if run.get("head_sha") != sha:
            reason = f"head_sha {run.get('head_sha')}"
        elif run.get("event") != "push":
            reason = f"event {run.get('event')}"
        elif run.get("head_branch") != branch:
            reason = f"branch {run.get('head_branch')}"
        elif run.get("path") != workflow_path:
            reason = f"workflow {run.get('path')}"
        if reason:
            notes.append(f"ignored run {run.get('id')} ({reason})")
        else:
            candidates.append(run)
    if not candidates:
        return None, notes
    candidates.sort(key=lambda run: int(run["id"]))
    for stale in candidates[:-1]:
        notes.append(f"ignored run {stale['id']} (superseded by run {candidates[-1]['id']})")
    return candidates[-1], notes


def head_reasons(compare_payload: dict, sha: str, branch: str) -> tuple[list[str], list[str]]:
    """Return (failure reasons, notes) for whether `sha` is still the source head of `branch`."""
    base = compare_payload.get("base_commit", {}).get("sha")
    if base != sha:
        return [f"compare base {base} does not match {sha}"], []
    status = compare_payload.get("status")
    if status == "identical":
        return [], []
    if status != "ahead":
        return [f"{sha} is not on the current {branch} history (compare status: {status})"], []
    commits = compare_payload.get("commits", [])
    if compare_payload.get("ahead_by") != len(commits) or not commits:
        return [f"{branch} moved past {sha}; the commit list is incomplete"], []
    files = {entry.get("filename") for entry in compare_payload.get("files", [])}
    foreign = [
        commit["sha"]
        for commit in commits
        if not METADATA_MESSAGE.match(commit.get("commit", {}).get("message", ""))
    ]
    if foreign or not files or not files <= METADATA_FILES:
        listed = sorted(f for f in files if f)
        changed = ", ".join(listed[:MAX_LISTED_FILES]) or "none listed"
        if len(listed) > MAX_LISTED_FILES:
            changed += f", +{len(listed) - MAX_LISTED_FILES} more"
        return [f"{branch} moved past {sha} with source changes (files: {changed})"], []
    return [], [f"{branch} is ahead of {sha} only by {len(commits)} Package.swift metadata commit(s)"]


def decide(
    sha: str,
    required: list[str],
    run: dict | None,
    check_runs_payload: dict | None,
    compare_payload: dict,
    branch: str = DEFAULT_BRANCH,
    ref: str | None = None,
) -> Decision:
    """Evaluate the gate for one snapshot of API data."""
    if not SHA_PATTERN.match(sha):
        return Decision(FAIL, [f"not a full lowercase commit SHA: {sha!r}"])
    if ref is not None and ref != f"refs/heads/{branch}":
        return Decision(FAIL, [f"workflow ref {ref} is not refs/heads/{branch}"])
    if not required:
        return Decision(FAIL, ["no required checks were declared"])

    reasons, notes = head_reasons(compare_payload, sha, branch)
    if reasons:
        return Decision(FAIL, reasons, notes)
    if run is None:
        return Decision(PENDING, [f"no CI push run for {sha} yet"], notes)

    run_url = run.get("html_url")
    if run.get("status") != "completed":
        return Decision(
            PENDING,
            [f"CI run {run.get('id')} attempt {run.get('run_attempt')} is {run.get('status')}"],
            notes,
            run_url,
        )

    latest: dict[str, dict] = {}
    for check in (check_runs_payload or {}).get("check_runs", []):
        if check.get("head_sha") != sha:
            notes.append(f"ignored check run {check.get('id')} (head_sha {check.get('head_sha')})")
            continue
        if check.get("check_suite", {}).get("id") != run.get("check_suite_id"):
            continue  # another workflow's suite (for example this publish workflow itself)
        name = check.get("name")
        previous = latest.get(name)
        if previous is None or int(check["id"]) > int(previous["id"]):
            if previous is not None:
                notes.append(f"superseded {name} check run {previous['id']}")
            latest[name] = check
        else:
            notes.append(f"superseded {name} check run {check['id']}")

    for name in required:
        check = latest.get(name)
        if check is None:
            reasons.append(f"required check '{name}' is missing from CI run {run.get('id')}")
        elif check.get("status") != "completed":
            reasons.append(f"required check '{name}' is {check.get('status')} in a completed run")
        elif check.get("conclusion") != "success":
            reasons.append(f"required check '{name}' concluded {check.get('conclusion')}")
    if run.get("conclusion") != "success":
        reasons.append(f"CI run {run.get('id')} concluded {run.get('conclusion')}")
    if reasons:
        return Decision(FAIL, reasons, notes, run_url)
    return Decision(PASS, [f"all {len(required)} required checks succeeded for {sha}"], notes, run_url)


class GitHubClient:
    """Minimal read-only REST client (standard library only)."""

    def __init__(self, repo: str, token: str, api_url: str = DEFAULT_API_URL):
        self.repo = repo
        self.token = token
        self.api_url = api_url.rstrip("/")

    def get(self, path: str, params: dict | None = None) -> tuple[dict, str | None]:
        url = f"{self.api_url}/repos/{self.repo}/{path}"
        if params:
            url += "?" + urllib.parse.urlencode(params)
        return self._get_url(url)

    def _get_url(self, url: str) -> tuple[dict, str | None]:
        request = urllib.request.Request(
            url,
            headers={
                "Accept": "application/vnd.github+json",
                "Authorization": f"Bearer {self.token}",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "release-gate",
            },
        )
        with urllib.request.urlopen(request, timeout=30) as response:
            link = response.headers.get("Link")
            return json.loads(response.read().decode("utf-8")), _next_link(link)

    def workflow_runs(self, workflow_path: str, sha: str, branch: str) -> dict:
        workflow_file = Path(workflow_path).name
        payload, _ = self.get(
            f"actions/workflows/{workflow_file}/runs",
            {"head_sha": sha, "event": "push", "branch": branch, "per_page": PAGE_SIZE},
        )
        return payload

    def check_runs(self, check_suite_id: int) -> dict:
        payload, next_url = self.get(
            f"check-suites/{check_suite_id}/check-runs",
            {"filter": "all", "per_page": PAGE_SIZE},
        )
        runs = list(payload.get("check_runs", []))
        while next_url:
            page, next_url = self._get_url(next_url)
            runs.extend(page.get("check_runs", []))
        return {"total_count": len(runs), "check_runs": runs}

    def compare(self, sha: str, branch: str) -> dict:
        payload, _ = self.get(f"compare/{sha}...{urllib.parse.quote(branch, safe='')}")
        return payload


def _next_link(link_header: str | None) -> str | None:
    if not link_header:
        return None
    for part in link_header.split(","):
        match = re.match(r'\s*<([^>]+)>;\s*rel="next"', part)
        if match:
            return match.group(1)
    return None


def evaluate_once(client, sha: str, required: list[str], branch: str, workflow_path: str, ref: str | None) -> Decision:
    compare_payload = client.compare(sha, branch)
    run, run_notes = select_run(client.workflow_runs(workflow_path, sha, branch), sha, branch, workflow_path)
    checks = None
    if run is not None and run.get("status") == "completed":
        checks = client.check_runs(run["check_suite_id"])
    decision = decide(sha, required, run, checks, compare_payload, branch, ref)
    decision.notes = run_notes + decision.notes
    return decision


def wait_for_decision(
    evaluate: Callable[[], Decision],
    timeout_seconds: float,
    poll_seconds: float,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
    log: Callable[[str], None] = print,
) -> Decision:
    """Poll until the gate passes or fails; a pending gate past the deadline fails closed."""
    deadline = clock() + timeout_seconds
    while True:
        try:
            decision = evaluate()
        except urllib.error.HTTPError as error:
            if error.code in FATAL_HTTP_STATUSES:
                return Decision(FAIL, [f"GitHub API error {error.code}: {error.reason}"])
            decision = Decision(PENDING, [f"transient GitHub API error {error.code}"])
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as error:
            decision = Decision(PENDING, [f"transient GitHub API error: {error}"])
        if decision.state != PENDING:
            return decision
        log("pending: " + "; ".join(decision.reasons))
        if clock() + poll_seconds > deadline:
            decision.state = FAIL
            decision.reasons.append(f"timed out after {timeout_seconds:.0f}s waiting for CI")
            return decision
        sleep(poll_seconds)


def render_markdown(sha: str, required: list[str], decision: Decision) -> str:
    lines = [
        "## Release gate",
        "",
        f"- Commit: `{sha}`",
        f"- Decision: **{decision.state.upper()}**",
        f"- Required checks: {', '.join(f'`{name}`' for name in required)}",
    ]
    if decision.run_url:
        lines.append(f"- CI run: {decision.run_url}")
    lines += [f"- {reason}" for reason in decision.reasons]
    if decision.notes:
        lines += ["", "<details><summary>Notes</summary>", ""]
        lines += [f"- {note}" for note in decision.notes]
        lines += ["", "</details>"]
    return "\n".join(lines) + "\n"


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--sha", required=True)
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY"))
    parser.add_argument("--branch", default=DEFAULT_BRANCH)
    parser.add_argument("--ref", help="the triggering ref (GITHUB_REF); must be the release branch")
    parser.add_argument("--workflow", default=DEFAULT_WORKFLOW, help="CI workflow file path")
    parser.add_argument("--timeout-seconds", type=float, default=0.0)
    parser.add_argument("--poll-seconds", type=float, default=60.0)
    parser.add_argument("--json-out", type=Path)
    parser.add_argument("--markdown-out", type=Path)
    parser.add_argument("--github-output", type=Path, default=os.environ.get("GITHUB_OUTPUT"))
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if not args.repo or not token:
        print("ERROR: --repo (or GITHUB_REPOSITORY) and GH_TOKEN are required", file=sys.stderr)
        return 1
    try:
        required = required_jobs_from_workflow(Path(args.workflow).read_text(encoding="utf-8"))
    except (OSError, GateError) as error:
        print(f"ERROR: cannot read required checks from {args.workflow}: {error}", file=sys.stderr)
        return 1

    client = GitHubClient(args.repo, token, os.environ.get("GITHUB_API_URL", DEFAULT_API_URL))
    decision = wait_for_decision(
        lambda: evaluate_once(client, args.sha, required, args.branch, args.workflow, args.ref),
        timeout_seconds=args.timeout_seconds,
        poll_seconds=args.poll_seconds,
    )

    markdown = render_markdown(args.sha, required, decision)
    sys.stdout.write(markdown)
    if args.markdown_out:
        with args.markdown_out.open("a", encoding="utf-8") as handle:
            handle.write(markdown)
    if args.json_out:
        payload = {"sha": args.sha, "required": required, **decision.to_json()}
        args.json_out.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    if decision.state == PASS and args.github_output:
        with args.github_output.open("a", encoding="utf-8") as handle:
            handle.write(f"sha={args.sha}\n")
    return 0 if decision.state == PASS else 1


if __name__ == "__main__":
    sys.exit(main())
