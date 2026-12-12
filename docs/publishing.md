# Publishing

This document describes how KMP-FaceLink is published to **GitHub Packages** (Android/JVM/Wasm Maven artifacts) and **GitHub Releases + SPM** (iOS XCFrameworks).

> Maven Central, Gradle Plugin Portal, and GPG signing were intentionally removed. GitHub Packages is the sole Maven channel; SPM via `Package.swift` is the sole iOS channel.

## Architecture Overview

Publishing is fully automated via GitHub Actions (`.github/workflows/publish-github-packages.yml`). **Every merge to `master`** triggers:

0. **Release gate** — `scripts/release_gate.py` waits (bounded) for the CI workflow's `push` run on the same commit and passes only when every CI job succeeded for that exact SHA and the SHA is still the `master` head. See [Release gate](#release-gate).
1. **Version resolution** — `0.<minor>.<UTC YYYYMMDDHHMM>` (MAJOR.MINOR from `VERSION_NAME`, patch replaced by a UTC timestamp). Each merge yields a unique, immutable version, so there are no `-SNAPSHOT` artifacts and no 409 conflicts.
2. **GitHub Packages** — all publishable modules are published to `https://maven.pkg.github.com/rioX432/KMP-FaceLink`.
3. **XCFramework builds** — each iOS-capable module is built into a release XCFramework and zipped.
4. **Release candidate** — `scripts/release_manifest.py` writes `release-manifest.json`, binding the gated source SHA, version, Maven module inventory and the SHA-256 of every zip, and verifies it. Maven publication waits for this step.
5. **GitHub Release and Package.swift** — see [Immutable release assembly](#immutable-release-assembly). The release is prepared as a draft, `Package.swift` is committed as a direct child of the source commit, the `v<version>` tag is created once on that commit, and the draft is published. Nothing is force-pushed.

`workflow_dispatch` is also available for manual publishing, optionally with an explicit `version` input (e.g. `0.3.0`) instead of the auto timestamp.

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

The publish workflow and CI both start on the same `master` push, so the first publish job, `Release gate`, polls the GitHub REST API until CI has finished (at most 170 minutes) and then decides for the exact commit SHA (`github.sha`):

- **Required checks** are the job names declared in `.github/workflows/ci.yml` at that commit. Matrix jobs or expressions in job names are rejected because their check names cannot be known statically.
- **Only the CI `push` run on `master`** counts. A `pull_request` run can report the same head SHA while it tested a different merge commit, so it is ignored. If several push runs exist, the newest one counts.
- **Check runs are bound to that run's check suite.** A re-run keeps the suite; for each job name only the newest check run counts, so an older success cannot hide a newer failure and an older failure does not block a successful re-run.
- **Every required job must conclude `success`.** Missing, `failure`, `skipped`, `cancelled`, `neutral`, `timed_out`, `action_required`, `stale` or unknown conclusions fail the gate, as does a run conclusion other than `success` or a run that does not finish within the wait budget.
- **The SHA must still be the `master` head.** The only accepted difference is the publish workflow's own `Update Package.swift for v... [skip ci]` commits, which change nothing but `Package.swift`. If `master` moved on with any other change, the gate fails and the newer commit's own run publishes instead.
- **The triggering ref must be `refs/heads/master`**, including for `workflow_dispatch`.

Every later job checks out `needs.release-gate.outputs.sha`, never a branch name. Each job declares least-privilege token permissions (the workflow default is none): the gate reads `actions`, `checks` and `contents`; only `publish-packages` may write packages and only `create-release` may write contents. Maven publication starts only after the gate passed and every XCFramework built.

`workflow_dispatch` has a `dry_run` input. A dry run runs the gate, resolves the version and builds the XCFrameworks, and skips Maven publication and release creation.

Run the gate's tests with `python3 -m unittest scripts/test_release_gate.py`. They use trimmed recordings of real check-runs, workflow-runs and compare API responses under `scripts/fixtures/release_gate/`.

**Current defaults (owner decisions, unchanged here):**

- The workflow still triggers on every `master` push. Switching to manual or tag-driven publication is an owner decision.
- The repository settings are not changed. Optionally, the owner can make the CI job names required status checks in `master` branch protection; the gate does not depend on it.

## Immutable release assembly

`create-release` never moves a published ref:

1. Re-verify the downloaded release candidate against `release-manifest.json`.
2. Fail if the `v<version>` tag or a published release for it already exists. A draft release left by an interrupted attempt of the same version was never published, so it is deleted and recreated.
3. Create a **draft** release targeting the exact source SHA with the zips and `release-manifest.json` attached, then check every uploaded asset's `state`, `size` and `digest` (`sha256:...`) against the manifest.
4. Generate `Package.swift` from the draft's REST API asset URLs and check its checksums and URLs against the manifest and the draft.
5. Commit `Package.swift` on top of the source SHA (`Update Package.swift for v<version> [skip ci]`) and check that this release-metadata commit has the source SHA as its only parent and changes nothing but `Package.swift`.
6. Push the tag once with a plain `git push` (rejected if the tag appeared meanwhile), publish the draft, and re-check the published assets and the tag target.
7. Mirror `Package.swift` to `master` (unchanged default): if `master` is still the source SHA, the tagged commit is fast-forwarded onto it; otherwise the same `Package.swift` is committed on top of the current `master`. The tag and release do not depend on this step.

So the tag always points at "binaries' source commit + `Package.swift`", even when other merges land while the run is in progress. The job summary records both SHAs, and the manifest is attached to the release.

Run the manifest tests with `python3 -m unittest scripts/test_release_manifest.py`.

## Qualification reports and release claims

Publication does not make a qualification claim: every release produced by this workflow is an
**unqualified** channel. `scripts/qualification_report.py` is the only path to a certified claim and
is not wired into the publish workflow (owner decision pending). It is described in
[Quality Gates — Qualification reports](quality-gates.md#qualification-reports). A certified claim is
accepted only when `check-release --channel certified --profile <id>` regenerates the stored report
byte-for-byte from its inputs, the report is bound to this release's `release-manifest.json` digest,
and every claimed profile is still qualified on the release date. Reports assembled from the
synthetic fixtures are refused for every channel.

**Recovering from a partial failure:** if the run fails after the tag push but before the draft is published, the tag is already correct; verify the draft's assets and publish it (`gh release edit v<version> --draft=false`). Do not move or recreate the tag. Re-running the workflow from the start resolves a new timestamp version.

**Owner decisions kept as-is:** the bot commit that mirrors `Package.swift` onto `master` remains. Binary target URLs remain REST API asset URLs; the GitHub API reported the repository as public on 2026-12-12, so whether to switch to public download URLs is an open owner decision.

## CI Details

- **Triggers**: push to `master`, or manual `workflow_dispatch` (optional explicit `version`, optional `dry_run`). Both go through the release gate.
- **Runner**: GitHub-hosted `macos-15` for the build jobs, with `scripts/setup-whisper-ios.sh`. macOS is required because `kmp-facelink-voice` has an iOS `whisper.cpp` cinterop, so the iOS klib publications cannot be built on Linux. Version resolution and release creation run on `ubuntu-latest`.
- **Auth**: the built-in `GITHUB_TOKEN` with per-job permissions (`packages: write` only for Maven publication, `contents: write` only for release creation), injected explicitly into the Gradle process as `GITHUB_TOKEN` / `GITHUB_ACTOR`.
- **No signing**: GitHub Packages does not require GPG signatures, so no `Sign` tasks run and no `.asc` artifacts are produced.

### Why timestamp versions

GitHub Packages **rejects overwriting an already-published release version** of a Maven artifact (HTTP 409). The `0.<minor>.<UTC timestamp>` scheme guarantees a fresh version on every merge, avoiding both `-SNAPSHOT` mutability and 409 conflicts. To cut a clean named release, run `workflow_dispatch` with an explicit `version` (e.g. `0.3.0`).

## Releasing

### Automatic (default)

Merge a PR to `master`. Once CI is green for the merge commit, the workflow publishes `0.<minor>.<timestamp>` to GitHub Packages, builds the XCFrameworks, and creates the matching GitHub Release. No manual steps. If CI fails, or another merge lands before CI finishes, that commit is not published.

### Manual / named version

1. (Optional) bump `VERSION_NAME` in `gradle.properties` to change the `MAJOR.MINOR` base.
2. Trigger the workflow manually:
   ```bash
   gh workflow run publish-github-packages.yml --ref master -f version=0.3.0
   ```
   An existing tag for that version makes the run fail; tags are never moved. Add `-f dry_run=true` to gate and build without publishing anything.

### Verify

- [ ] Check [Packages](https://github.com/rioX432?tab=packages&repo_name=KMP-FaceLink) for the published Maven artifacts
- [ ] Check the [Releases](https://github.com/rioX432/KMP-FaceLink/releases) page for XCFramework downloads
- [ ] Verify the `v<version>` tag points at an `Update Package.swift for v<version> [skip ci]` commit whose parent is the gated source commit, and that `master` carries the same `Package.swift`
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
| `VERSION_NAME` | `0.3.0` | `MAJOR.MINOR` base for the timestamp version |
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
4. The manifest is committed on top of the source commit with `[skip ci]`, the tag is created on that commit, the draft is published, and `Package.swift` is mirrored to `master`

Binary target URLs use the API asset form `https://api.github.com/repos/<repo>/releases/assets/<id>.zip` because the repo was **private** when this scheme was chosen (SwiftPM authenticates via token / `.netrc`); see the owner decisions under [Immutable release assembly](#immutable-release-assembly).

**Frameworks covered** (10 XCFrameworks):

`KMPFaceLink`, `KMPFaceLinkAvatar`, `KMPFaceLinkActions`, `KMPFaceLinkVoice`, `KMPFaceLinkLlm`, `KMPFaceLinkPipeline`, `KMPFaceLinkNetworking`, `KMPFaceLinkVMC`, `KMPFaceLinkIFM`, `KMPFaceLinkInteract`

**If the `master` mirror push fails:**

The workflow pushes as `github-actions[bot]`. If branch protection or a concurrent merge rejects the mirror push, the tag and release are already complete and correct. Copy `Package.swift` from the tag onto `master` in a normal commit. Never move the tag.
