#!/usr/bin/env python3
"""Release gate: allow publication only for an exact commit whose CI checks all succeeded.

The gate answers one question for one 40-character commit SHA: is that SHA on the release
branch's history, and did the CI workflow's push run on the release branch finish with every
required job concluding `success` for it? Anything else fails closed: a commit that is not on the
branch, a release-request tag that no longer points at the SHA, a missing run or job, a failed,
skipped, cancelled, neutral, timed_out or otherwise non-success conclusion, or a run that never
finishes within the wait budget.

Inputs come from the GitHub REST API:
  * GET /repos/{repo}/git/ref/tags/{tag} (+ git/tags/{sha} for annotated tags)   (tag target)
  * GET /repos/{repo}/commits/{sha}   (is the SHA a Package.swift release-metadata commit?)
  * GET /repos/{repo}/actions/workflows/{workflow}/runs?head_sha=...   (workflow runs)
  * GET /repos/{repo}/check-suites/{check_suite_id}/check-runs?filter=all   (check runs)
  * GET /repos/{repo}/compare/{sha}...{branch}   (is the SHA on the branch history?)

Binding rules:
  * Only `push` runs of the CI workflow file on the release branch count. A `pull_request` run can
    carry the same head SHA while having tested a different merge commit.
  * Check runs are bound to the selected run through its `check_suite_id`; a re-run keeps the
    suite, so for each job name only the newest check run (highest id) counts and older attempts
    are reported as superseded.
  * Required job names are read from the CI workflow file at the gated commit.
  * The workflow ref must be the release branch or a release-request tag
    (`refs/tags/release/vX.Y.Z`); a tag must still point at the gated SHA.
  * The branch may be ahead of the SHA by any commits: a release-request tag names an explicit,
    possibly older, commit. A commit behind or diverged from the branch fails.
  * A release-metadata commit (the publish workflow's own `Update Package.swift for v... [skip ci]`
    commit: one parent, Package.swift only) never gets a CI run, so its CI result is taken from
    its parent, following at most METADATA_CHAIN_LIMIT such commits. Its source is identical.
  * A commit that is behind the branch head and has no CI push run never gets one (push runs
    are created for the pushed tip commit only), so it fails at once instead of waiting.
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

from release_tag import is_release_tag_ref

PASS = "pass"
FAIL = "fail"
PENDING = "pending"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
METADATA_FILES = frozenset({"Package.swift"})
METADATA_MESSAGE = re.compile(r"^Update Package\.swift for v\S+ \[skip ci\]")
METADATA_CHAIN_LIMIT = 5
DEFAULT_WORKFLOW = ".github/workflows/ci.yml"
DEFAULT_BRANCH = "master"
DEFAULT_API_URL = "https://api.github.com"
PAGE_SIZE = 100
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


def ancestry_reasons(compare_payload: dict, sha: str, branch: str) -> tuple[list[str], list[str]]:
    """Return (failure reasons, notes) for whether `sha` is on the history of `branch`."""
    base = compare_payload.get("base_commit", {}).get("sha")
    if base != sha:
        return [f"compare base {base} does not match {sha}"], []
    status = compare_payload.get("status")
    if status == "identical":
        return [], []
    if status == "ahead":
        return [], [f"{branch} is {compare_payload.get('ahead_by')} commit(s) ahead of {sha}"]
    return [f"{sha} is not on the current {branch} history (compare status: {status})"], []


def is_metadata_commit(commit_payload: dict) -> bool:
    """True for the publish workflow's own Package.swift-only commit with a single parent."""
    message = commit_payload.get("commit", {}).get("message", "")
    parents = commit_payload.get("parents", [])
    files = {entry.get("filename") for entry in commit_payload.get("files", [])}
    return bool(METADATA_MESSAGE.match(message)) and len(parents) == 1 and bool(files) and files <= METADATA_FILES


def resolve_ci_sha(get_commit: Callable[[str], dict], sha: str) -> tuple[str, list[str]]:
    """Return the commit whose CI result stands for `sha`, skipping release-metadata commits."""
    current, notes = sha, []
    for _ in range(METADATA_CHAIN_LIMIT + 1):
        payload = get_commit(current)
        if payload.get("sha") != current:
            raise GateError(f"commit lookup for {current} returned {payload.get('sha')}")
        if not is_metadata_commit(payload):
            return current, notes
        parent = payload["parents"][0]["sha"]
        notes.append(f"{current} is a Package.swift release-metadata commit; using CI of its parent {parent}")
        current = parent
    raise GateError(f"more than {METADATA_CHAIN_LIMIT} consecutive release-metadata commits above {sha}")


def ref_reasons(ref: str | None, branch: str, sha: str, ref_sha: str | None) -> list[str]:
    """The workflow must run for the release branch or a release-request tag pointing at `sha`."""
    if ref is None or ref == f"refs/heads/{branch}":
        return []
    if not is_release_tag_ref(ref):
        return [f"workflow ref {ref} is neither refs/heads/{branch} nor a release-request tag"]
    if ref_sha != sha:
        return [f"{ref} points at {ref_sha}, not at the gated commit {sha}"]
    return []


def decide(
    sha: str,
    required: list[str],
    run: dict | None,
    check_runs_payload: dict | None,
    compare_payload: dict,
    branch: str = DEFAULT_BRANCH,
    ref: str | None = None,
    ci_sha: str | None = None,
    ref_sha: str | None = None,
) -> Decision:
    """Evaluate the gate for one snapshot of API data.

    `sha` is the commit to release; `ci_sha` (default `sha`) is the commit whose CI run counts,
    which differs only for release-metadata commits; `ref_sha` is the commit a tag ref points at.
    """
    ci_sha = sha if ci_sha is None else ci_sha
    for value in (sha, ci_sha):
        if not SHA_PATTERN.match(value):
            return Decision(FAIL, [f"not a full lowercase commit SHA: {value!r}"])
    reasons = ref_reasons(ref, branch, sha, ref_sha)
    if reasons:
        return Decision(FAIL, reasons)
    if not required:
        return Decision(FAIL, ["no required checks were declared"])

    reasons, notes = ancestry_reasons(compare_payload, sha, branch)
    if reasons:
        return Decision(FAIL, reasons, notes)
    if run is None:
        if compare_payload.get("status") == "ahead":
            return Decision(
                FAIL,
                [f"no CI push run on {branch} for {ci_sha}, and {branch} has moved past it: push runs are "
                 f"created only for the pushed tip commit, so tag a commit that has a green CI push run"],
                notes,
            )
        return Decision(PENDING, [f"no CI push run for {ci_sha} yet"], notes)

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
        if check.get("head_sha") != ci_sha:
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
    return Decision(PASS, [f"all {len(required)} required checks succeeded for {ci_sha}"], notes, run_url)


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

    def commit(self, sha: str) -> dict:
        payload, _ = self.get(f"commits/{sha}")
        return payload

    def tag_commit(self, ref: str) -> str:
        """Return the commit a tag ref points at, peeling an annotated tag object."""
        tag = ref[len("refs/tags/"):]
        payload, _ = self.get(f"git/ref/tags/{urllib.parse.quote(tag, safe='/')}")
        return peel_tag(payload, lambda tag_sha: self.get(f"git/tags/{tag_sha}")[0])


def peel_tag(ref_payload: dict, get_tag: Callable[[str], dict]) -> str:
    """Follow `git/ref` (and `git/tags` for annotated tags) to the tagged commit SHA."""
    target = ref_payload.get("object", {})
    for _ in range(METADATA_CHAIN_LIMIT):
        if target.get("type") == "commit":
            return target.get("sha")
        if target.get("type") != "tag":
            raise GateError(f"tag points at a {target.get('type')} object, not a commit")
        target = get_tag(target.get("sha")).get("object", {})
    raise GateError("tag chain is too deep")


def _next_link(link_header: str | None) -> str | None:
    if not link_header:
        return None
    for part in link_header.split(","):
        match = re.match(r'\s*<([^>]+)>;\s*rel="next"', part)
        if match:
            return match.group(1)
    return None


def evaluate_once(client, sha: str, required: list[str], branch: str, workflow_path: str, ref: str | None) -> Decision:
    if not SHA_PATTERN.match(sha):
        return Decision(FAIL, [f"not a full lowercase commit SHA: {sha!r}"])
    ref_sha = client.tag_commit(ref) if ref is not None and is_release_tag_ref(ref) else None
    ci_sha, chain_notes = resolve_ci_sha(client.commit, sha)
    compare_payload = client.compare(sha, branch)
    run, run_notes = select_run(client.workflow_runs(workflow_path, ci_sha, branch), ci_sha, branch, workflow_path)
    checks = None
    if run is not None and run.get("status") == "completed":
        checks = client.check_runs(run["check_suite_id"])
    decision = decide(sha, required, run, checks, compare_payload, branch, ref, ci_sha, ref_sha)
    decision.notes = chain_notes + run_notes + decision.notes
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
        except GateError as error:
            return Decision(FAIL, [str(error)])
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
    parser.add_argument(
        "--ref", help="the triggering ref (GITHUB_REF): the release branch or a release-request tag"
    )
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
