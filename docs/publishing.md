# Publishing

This document describes how KMP-FaceLink is published to **GitHub Packages** (Android/JVM/Wasm Maven artifacts) and **GitHub Releases + SPM** (iOS XCFrameworks).

> Maven Central, Gradle Plugin Portal, and GPG signing were intentionally removed. GitHub Packages is the sole Maven channel; SPM via `Package.swift` is the sole iOS channel.

## Architecture Overview

Publishing runs in GitHub Actions (`.github/workflows/publish-github-packages.yml`) **only when a maintainer pushes a release-request tag** `release/v<MAJOR>.<MINOR>.<PATCH>` on a commit of `master` (see [Releasing](#releasing)). Merging to `master` publishes nothing. A release-request tag triggers:

0. **Version resolution** — `scripts/release_tag.py` takes the version from the tag (`release/v0.4.0` → `0.4.0`) and fails if the SwiftPM version tag `v<version>` already exists. See [Release tags](#release-tags).
1. **Release gate** — `scripts/release_gate.py` checks that the tagged commit is on `master`, that the tag still points at it, and that every CI job of its `master` push run succeeded (waiting, bounded, if CI is still running). See [Release gate](#release-gate).
2. **GitHub Packages** — all publishable modules are published to `https://maven.pkg.github.com/rioX432/KMP-FaceLink`.
3. **XCFramework builds** — each iOS-capable module is built into a release XCFramework and zipped.
4. **Release candidate** — `scripts/release_manifest.py` writes `release-manifest.json`, binding the gated source SHA, version, Maven module inventory and the SHA-256 of every zip, and verifies it. Maven publication waits for this step.
5. **GitHub Release and Package.swift** — see [Immutable release assembly](#immutable-release-assembly). The release is prepared as a draft, `Package.swift` is committed as a direct child of the tagged commit, the SwiftPM version tag `v<version>` is created once on that commit, and the draft is published. Nothing is force-pushed.

`workflow_dispatch` remains for rehearsals: it defaults to `dry_run`, and it can publish only when dispatched on a release-request tag ref. See [Releasing](#releasing).

## Release tags

Two tags exist per release, and only the first is pushed by a person:

| Tag | Pushed by | Points at | Read by |
|-----|-----------|-----------|---------|
| `release/v0.4.0` (release request) | maintainer | the `master` commit to release | the publish workflow (`on.push.tags`) |
| `v0.4.0` (SwiftPM version tag) | the workflow | the release-metadata commit: the requested commit + regenerated `Package.swift` | SwiftPM, GitHub Release |

Why not push `v0.4.0` directly: SwiftPM resolves a version requirement to a git tag (`v1.2.3` and `1.2.3` both parse as versions, see [`Version(tag:)`](https://github.com/swiftlang/swift-package-manager/blob/e9609fef9f394d0cf0dfa1093f783ce4690bd04e/Sources/Basics/Version%2BExtensions.swift)) and loads `Package.swift` from that tag's tree ([`SourceControlPackageContainer`](https://github.com/swiftlang/swift-package-manager/blob/e9609fef9f394d0cf0dfa1093f783ce4690bd04e/Sources/Workspace/PackageContainer/SourceControlPackageContainer.swift)). `Package.swift` must carry this release's XCFramework URLs and checksums, which only exist after the binaries were built from the requested commit, and a pushed tag cannot be moved without force. So the version tag is created once, by the workflow, on the commit that carries the right `Package.swift`. `release/v0.4.0` does not parse as a SwiftPM version (it does not start with `v` and is not a version string), so consumers never resolve the requested commit's stale `Package.swift`. Creating both `v0.4.0` and `0.4.0` on different commits is avoided on purpose: SwiftPM then silently prefers the tag without `v` (the source carries a `FIXME: Warn if the two tags point to different git references`).

Tag rules enforced by `scripts/release_tag.py` and the workflow filter `release/v[0-9]+.[0-9]+.[0-9]+` ([filter pattern cheat sheet](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#filter-pattern-cheat-sheet)):

- `MAJOR.MINOR.PATCH` numbers only, no leading zeros, no pre-release suffix (`release/v0.4.0-rc.1` does not trigger, and is rejected on dispatch).
- The `v<version>` tag must not exist yet; an existing tag is never reused or moved.
- The version is not tied to `VERSION_NAME` in `gradle.properties`; Gradle receives it as `-PVERSION_NAME=<version>`. Timestamp-style versions such as `0.3.202612130900` remain valid if you want to continue that series.

The workflow file is read from the tagged commit ("Each workflow run will use the version of the workflow that is present in the associated commit SHA or Git ref of the event", [Workflows: Workflow triggers](https://docs.github.com/en/actions/concepts/workflows-and-actions/workflows#workflow-triggers)), so only commits that already contain the tag trigger can be released this way. The workflow pushes `v<version>` with `GITHUB_TOKEN`, and events triggered by `GITHUB_TOKEN` (other than `workflow_dispatch` and `repository_dispatch`) do not create workflow runs ([GITHUB_TOKEN](https://docs.github.com/en/actions/concepts/security/github_token)); `v<version>` does not match the trigger filter either.

### Published Modules

| Module | Maven Artifact | SPM Product |
|--------|---------------|-------------|
| `kmp-facelink-bom` | `com.anotherball:kmp-facelink-bom` | -- (Maven BOM) |
| `kmp-facelink` | `com.anotherball:kmp-facelink` | `KMPFaceLink` |
| `kmp-facelink-avatar` | `com.anotherball:kmp-facelink-avatar` | `KMPFaceLinkAvatar` |
| `kmp-facelink-actions` | `com.anotherball:kmp-facelink-actions` | `KMPFaceLinkActions` |
| `kmp-facelink-interact` | `com.anotherball:kmp-facelink-interact` | `KMPFaceLinkInteract` |
| `kmp-facelink-compose` | `com.anotherball:kmp-facelink-compose` | -- (not yet exposed via SPM) |
| `kmp-facelink-voice` | `com.anotherball:kmp-facelink-voice` | `KMPFaceLinkVoice` |
| `kmp-facelink-llm` | `com.anotherball:kmp-facelink-llm` | `KMPFaceLinkLlm` |
| `kmp-facelink-pipeline` | `com.anotherball:kmp-facelink-pipeline` | `KMPFaceLinkPipeline` |
| `kmp-facelink-networking` | `com.anotherball:kmp-facelink-networking` | `KMPFaceLinkNetworking` |
| `kmp-facelink-vmc` | `com.anotherball:kmp-facelink-vmc` | `KMPFaceLinkVMC` |
| `kmp-facelink-ifm` | `com.anotherball:kmp-facelink-ifm` | `KMPFaceLinkIFM` |
| `kmp-facelink-stream` | `com.anotherball:kmp-facelink-stream` | -- (JVM only) |
| `kmp-facelink-vts` | `com.anotherball:kmp-facelink-vts` | -- (JVM only) |

The BOM (`kmp-facelink-bom`) is a `java-platform` module managing versions for all library modules. Android-only consumers can import it via `platform()`; **KMP consumers cannot use `platform()` in `commonMain.dependencies {}`** ([KT-58759](https://youtrack.jetbrains.com/issue/KT-58759)) and should use a version catalog with explicit `version.ref`. See [Quick Start Integration](quick-start-integration.md).

## Release gate

After version resolution, the `Release gate` job checks out the workflow ref (which resolves an annotated or lightweight tag to its commit) and decides for that exact commit SHA. If CI for it is still running, for example because the tag was pushed right after the merge, it polls the GitHub REST API until CI has finished (at most 170 minutes):

- **Required checks** are the job names declared in `.github/workflows/ci.yml` at that commit. Matrix jobs or expressions in job names are rejected because their check names cannot be known statically.
- **Only the CI `push` run on `master`** counts. A `pull_request` run can report the same head SHA while it tested a different merge commit, so it is ignored. If several push runs exist, the newest one counts.
- **Check runs are bound to that run's check suite.** A re-run keeps the suite; for each job name only the newest check run counts, so an older success cannot hide a newer failure and an older failure does not block a successful re-run.
- **Every required job must conclude `success`.** Missing, `failure`, `skipped`, `cancelled`, `neutral`, `timed_out`, `action_required`, `stale` or unknown conclusions fail the gate, as does a run conclusion other than `success` or a run that does not finish within the wait budget.
- **The SHA must be on the `master` history** (`compare` status `identical` or `ahead`). It does not have to be the head: a release tag names an explicit commit, and later merges do not invalidate it. A commit that is behind or diverged from `master` fails.
- **The triggering ref must be `refs/heads/master` or `refs/tags/release/vX.Y.Z`.** A tag must still point at the gated SHA (checked through `GET /repos/{repo}/git/ref/tags/...`, peeling annotated tags), so a deleted or re-pushed tag fails the gate.
- **A commit behind `master` without a CI push run fails at once.** Push runs exist only for the pushed tip commit ([`push` event: `GITHUB_SHA` is the "Tip commit pushed to the ref"](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#push)), so a commit that arrived as part of a larger push, such as a commit inside a merged PR, never gets one. Tag the merge commit instead.
- **Release-metadata commits inherit their parent's CI result.** The workflow's own `Update Package.swift for v... [skip ci]` commits (one parent, `Package.swift` only) never get a CI run. When `master`'s head is such a commit, tagging it is accepted: the gate uses the CI run of its nearest non-metadata ancestor (at most 5 metadata commits deep), whose source is identical.

Every job after the gate checks out `needs.release-gate.outputs.sha`, never a branch name (version resolution, which runs first, reads only the ref name and, for a `master` rehearsal, `gradle.properties`). Each job declares least-privilege token permissions (the workflow default is none): the gate reads `actions`, `checks` and `contents`; only `publish-packages` may write packages and only `create-release` may write contents. Maven publication starts only after the gate passed and every XCFramework built.

`workflow_dispatch` has a `dry_run` input (default `true`). A dry run resolves the version, runs the gate and builds and verifies the release candidate, and skips Maven publication and release creation.

Run the gate's tests with `python3 -m unittest scripts/test_release_gate.py`, and the version-resolution tests with `python3 -m unittest scripts/test_release_tag.py`. The gate tests use trimmed recordings of real check-runs, workflow-runs, compare, commit and git-ref API responses under `scripts/fixtures/release_gate/`.

**Owner decisions:**

- Publication is tag-driven (decided 2026-12-12); merging to `master` no longer publishes.
- The repository settings are not changed. Optionally, the owner can restrict who may create `release/v*` tags with a tag ruleset, and make the CI job names required status checks in `master` branch protection; the gate depends on neither.

## Immutable release assembly

`create-release` never moves a published ref:

1. Re-verify the downloaded release candidate against `release-manifest.json` (its `source_sha` is the tagged commit).
2. Fail if the `v<version>` tag or a published release for it already exists. A draft release left by an interrupted attempt of the same version was never published, so it is deleted and recreated.
3. Create a **draft** release targeting the exact source SHA with the zips and `release-manifest.json` attached, then check every uploaded asset's `state`, `size` and `digest` (`sha256:...`) against the manifest.
4. Generate `Package.swift` from the draft's REST API asset URLs and check its checksums and URLs against the manifest and the draft.
5. Commit `Package.swift` on top of the source SHA (`Update Package.swift for v<version> [skip ci]`) and check that this release-metadata commit has the source SHA as its only parent and changes nothing but `Package.swift`.
6. Push the tag once with a plain `git push` (rejected if the tag appeared meanwhile), publish the draft, and re-check the published assets and the tag target.
7. Mirror `Package.swift` to `master` (unchanged default), but only if this version is newer than the `let version` in `master`'s `Package.swift`, so a patch on an older line (for example `0.3.1` after `0.4.0`) never regresses `master`. If `master` is still the source SHA, the tagged commit is fast-forwarded onto it; otherwise the same `Package.swift` is committed on top of the current `master`. The tag and release do not depend on this step.

So the `v<version>` tag always points at "binaries' source commit + `Package.swift`", even when the tagged commit is older than `master` or other merges land while the run is in progress. The job summary records both SHAs, and the manifest is attached to the release.

Run the manifest tests with `python3 -m unittest scripts/test_release_manifest.py`.

**Recovering from a partial failure:**

- Failed before Maven publication (gate, XCFramework build, candidate): fix the cause and re-run the failed jobs of the same run, or dispatch the workflow on the same release tag (`gh workflow run publish-github-packages.yml --ref release/v<version> -f dry_run=false`). Nothing was published yet.
- Failed after Maven publication but before the `v<version>` tag was pushed: GitHub Packages rejects re-publishing the same version (HTTP 409), so a re-run of that version cannot succeed. Push a new release tag for the next patch version.
- Failed after the `v<version>` tag push but before the draft is published: the tag is already correct; verify the draft's assets and publish it (`gh release edit v<version> --draft=false`). Do not move or recreate either tag.

**Owner decisions kept as-is:** the bot commit that mirrors `Package.swift` onto `master` remains. Binary target URLs remain REST API asset URLs; the GitHub API reported the repository as public on 2026-12-12, so whether to switch to public download URLs is an open owner decision.

## Qualification reports and release claims

Publication does not make a qualification claim: every release produced by this workflow is an
**unqualified** channel. `scripts/qualification_report.py` is the only path to a certified claim and
is not wired into the publish workflow (owner decision pending). It is described in
[Quality Gates — Qualification reports](quality-gates.md#qualification-reports). A certified claim is
accepted only when `check-release --channel certified --profile <id>` regenerates the stored report
byte-for-byte from its inputs, the report is bound to this release's `release-manifest.json` digest,
and every claimed profile is still qualified on the release date. Reports assembled from the
synthetic fixtures are refused for every channel.

## CI Details

- **Triggers**: push of a `release/v<MAJOR>.<MINOR>.<PATCH>` tag, or manual `workflow_dispatch` (`dry_run` defaults to `true`; publishing requires a release-tag ref; optional `version` must match the tag, or names the rehearsal version on `master`). Both go through version resolution and the release gate. Releases share one concurrency group; dry runs do not.
- **Runner**: GitHub-hosted `macos-15` for the build jobs, with `scripts/setup-whisper-ios.sh`. macOS is required because `kmp-facelink-voice` has an iOS `whisper.cpp` cinterop, so the iOS klib publications cannot be built on Linux. Version resolution and release creation run on `ubuntu-latest`.
- **Auth**: the built-in `GITHUB_TOKEN` with per-job permissions (`packages: write` only for Maven publication, `contents: write` only for release creation), injected explicitly into the Gradle process as `GITHUB_TOKEN` / `GITHUB_ACTOR`.
- **No signing**: GitHub Packages does not require GPG signatures, so no `Sign` tasks run and no `.asc` artifacts are produced.

### Versions are published once

GitHub Packages **rejects overwriting an already-published release version** of a Maven artifact (HTTP 409), and the `v<version>` tag is never moved. Each version can therefore be released exactly once; pick a new version for every release tag. There are no `-SNAPSHOT` artifacts.

## Releasing

### Cut a release

1. Make sure the commit to release is on `master` and its CI `push` run is green (normally the latest merge commit; not a commit from inside a merged PR, see [Release gate](#release-gate)).
2. Create and push one release-request tag for it (push one tag at a time: GitHub creates no push event when more than three tags are pushed at once, and a newer queued release cancels a pending one):
   ```bash
   git fetch origin master
   git tag release/v0.4.0 origin/master        # or a specific master commit SHA
   git push origin refs/tags/release/v0.4.0
   ```
3. Watch the run (`gh run list --workflow publish-github-packages.yml`). It publishes `0.4.0` to GitHub Packages, creates the GitHub Release `v0.4.0` with the XCFrameworks, creates the SwiftPM tag `v0.4.0` on the release-metadata commit and mirrors `Package.swift` to `master` when `0.4.0` is the newest release.

Keep the `release/v<version>` tag after the release: it records which commit was requested. Do not push `v<version>` tags by hand.

### Rehearse (dry run)

```bash
# Gate and build the current master head as version 0.4.0 without publishing anything
gh workflow run publish-github-packages.yml --ref master -f version=0.4.0

# Or rehearse an already pushed release-request tag (dry_run defaults to true)
gh workflow run publish-github-packages.yml --ref release/v0.4.0
```

A dry run uploads the release candidate (zips + `release-manifest.json`) as a workflow artifact. Dispatching on `master` with `-f dry_run=false` fails in version resolution.

### Verify

- [ ] Check [Packages](https://github.com/rioX432?tab=packages&repo_name=KMP-FaceLink) for the published Maven artifacts
- [ ] Check the [Releases](https://github.com/rioX432/KMP-FaceLink/releases) page for XCFramework downloads
- [ ] Verify the `v<version>` tag points at an `Update Package.swift for v<version> [skip ci]` commit whose parent is the commit `release/v<version>` points at, and that `master` carries the same `Package.swift` (unless a newer version was already released)
- [ ] Verify SPM resolution by adding the package in a fresh Xcode project (with an authenticated GitHub token if the repository is private)
- [ ] Check API docs at https://riox432.github.io/KMP-FaceLink/

## Local Development

Test the publishing configuration locally without publishing to GitHub Packages:

```bash
# Publish all modules to the local Maven repository (~/.m2/repository/)
./gradlew publishToMavenLocal

# Verify the artifacts were created
ls ~/.m2/repository/com/anotherball/kmp-facelink/
```

Then in your consuming project, add `mavenLocal()` to the repositories block:

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
}
```

## Configuration Reference

### Gradle Properties (`gradle.properties`)

| Property | Value | Purpose |
|----------|-------|---------|
| `GROUP` | `com.anotherball` | Maven group ID |
| `VERSION_NAME` | `0.3.0` | Version for local builds and the default rehearsal version on `master`; releases take the version from the tag |
| `POM_URL` | GitHub repo URL | POM project URL |
| `POM_SCM_URL` | GitHub repo URL | Source control URL |
| `POM_SCM_CONNECTION` | `scm:git:git://...` | Read-only SCM connection |
| `POM_SCM_DEV_CONNECTION` | `scm:git:ssh://...` | Developer SCM connection |
| `POM_LICENCE_NAME` | `MIT License` | License name |
| `POM_LICENCE_URL` | MIT URL | License URL |
| `POM_DEVELOPER_ID` | `anotherball` | Developer identifier |
| `POM_DEVELOPER_NAME` | `anotherball` | Developer display name |

### Environment Variables (CI)

| Variable | Source | Purpose |
|----------|--------|---------|
| `GITHUB_TOKEN` | Built-in (`secrets.GITHUB_TOKEN`) | GitHub Packages auth + release creation |
| `GITHUB_ACTOR` | Built-in (`github.actor`) | Publishing username |

## Troubleshooting

### Package.swift Generation

`Package.swift` is regenerated from the GitHub Release assets on every run by `scripts/generate-package-swift.py`.

**How it works:**

1. The workflow builds each XCFramework and zips it, then creates a draft release with the zips attached
2. `gh api /repos/<repo>/releases/<id>` is dumped to `release.json`
3. `scripts/generate-package-swift.py Package.swift <version> release.json release-assets` regenerates the manifest: for each framework it reads the REST API asset URL from `release.json` and computes the SHA-256 of the local zip
4. The manifest is committed on top of the tagged source commit with `[skip ci]`, the `v<version>` tag is created on that commit, the draft is published, and `Package.swift` is mirrored to `master` if this is the newest release

Binary target URLs use the API asset form `https://api.github.com/repos/<repo>/releases/assets/<id>.zip` because the repo was **private** when this scheme was chosen (SwiftPM authenticates via token / `.netrc`); see the owner decisions under [Immutable release assembly](#immutable-release-assembly).

**Frameworks covered** (10 XCFrameworks):

`KMPFaceLink`, `KMPFaceLinkAvatar`, `KMPFaceLinkActions`, `KMPFaceLinkVoice`, `KMPFaceLinkLlm`, `KMPFaceLinkPipeline`, `KMPFaceLinkNetworking`, `KMPFaceLinkVMC`, `KMPFaceLinkIFM`, `KMPFaceLinkInteract`

**If the `master` mirror push fails:**

The workflow pushes as `github-actions[bot]`. If branch protection or a concurrent merge rejects the mirror push, the tag and release are already complete and correct. Copy `Package.swift` from the tag onto `master` in a normal commit. Never move the tag.
