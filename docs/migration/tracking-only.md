# Tracking-only scope: module inventory and migration plan

**Status: removal complete (#973 S02–S07).** This document and
[`tracking-scope.json`](tracking-scope.json) classify every Gradle project and distribution entry,
list what each removal touches, and record every completed step in the [migration log](#migration-log).

**Owner decision (2026-12-12).** The owner approved the tracking-only scope: `kmp-facelink-pipeline`,
`-llm`, `-voice`, `-actions` (after extracting recording/playback) and `-interact` are removed, and
`CLAUDE.md` Core Values and Won't Do are to be updated to match. All five modules are now removed;
no project carries the `removal-approved` disposition any more.

Baseline: master `28575e947ab85809a1d12000942f9d5899f9b96e` (2026-12-12). PR #1014 drafted an
earlier version of this inventory; its classifications are reused and extended here.

## Verification

```bash
python3 scripts/verify_tracking_scope_inventory.py          # inventory vs. repository
python3 -m unittest scripts/test_verify_tracking_scope_inventory.py
./gradlew verifyTrackingScopeInventory testTrackingScopeInventory   # both are part of sdkQualityCheck
```

The verifier fails when `settings.gradle.kts` includes a project the inventory does not classify
(or the reverse), when an entry is duplicated or uses an unknown classification, and when the
inventory disagrees with any of these sources:

| Surface | Source |
| --- | --- |
| Gradle projects and included builds | `settings.gradle.kts` |
| Maven publication, POM descriptions, Dokka aggregation | `publishableModules`, `pomDescriptions`, `dokka(project(...))` in `build.gradle.kts` |
| BOM | `kmp-facelink-bom/build.gradle.kts` constraints |
| Declared XCFrameworks and project dependencies | each module's `build.gradle.kts` |
| XCFramework publication | `build-xcframeworks` matrix in `.github/workflows/publish-github-packages.yml` |
| SwiftPM | `CANONICAL_ORDER` in `scripts/generate-package-swift.py` and products in `Package.swift` |
| Inbound references | every tracked text file, scanned for each candidate's artifact name, Kotlin package and framework name |
| This document | the classification table and protected-contract list below |

It also fails when a retained library module depends on a candidate, when a candidate's
`removeAfter` order omits a dependent candidate or is cyclic, and when a protected contract's source
file is missing. The reference scan excludes the candidate's own directory and the paths in
`referenceScanExclusions` (`CHANGELOG.md`, `docs/adr/`, `docs/migration/`, `docs/research/` and the
verifier itself), because those are history or this inventory.

## Classification

| Project | Classification | Distribution today |
| --- | --- | --- |
| `:kmp-facelink` | `core-tracking` | Maven, BOM, Dokka, XCFramework + SwiftPM `KMPFaceLink` |
| `:kmp-facelink-avatar` | `tracking-adjacent` | Maven, BOM, Dokka, XCFramework + SwiftPM `KMPFaceLinkAvatar` |
| `:kmp-facelink-recording` | `tracking-adjacent` | Maven, BOM, Dokka, XCFramework (SwiftPM `KMPFaceLinkRecording` from the next release) |
| `:kmp-facelink-networking` | `tracking-adjacent` | Maven, BOM, Dokka, XCFramework + SwiftPM `KMPFaceLinkNetworking` |
| `:kmp-facelink-vmc` | `tracking-adjacent` | Maven, BOM, Dokka, XCFramework + SwiftPM `KMPFaceLinkVMC` |
| `:kmp-facelink-ifm` | `tracking-adjacent` | Maven, BOM, Dokka, XCFramework + SwiftPM `KMPFaceLinkIFM` |
| `:kmp-facelink-stream` | `tracking-adjacent` | Maven, BOM, Dokka (JVM only) |
| `:kmp-facelink-vts` | `tracking-adjacent` | Maven, BOM, Dokka (JVM only) |
| `:kmp-facelink-capture` | `internal-measurement` | None (declares `KMPFaceLinkCapture`, not published) |
| `:kmp-facelink-compose` | `tracking-adjacent` | Maven, BOM, Dokka (declares `KMPFaceLinkCompose`, not published) |
| `:kmp-facelink-bom` | `distribution` | Maven |
| `:sampleShared` | `sample` | None |
| `:androidApp` | `sample` | None |
| `:captureApp` | `internal-measurement` | None |

The included build `gradle-plugin` (`com.anotherball.facelink`) is `tooling`. Non-Gradle components
are classified in the JSON as well: `kmp-facelink-cbridge`, `unity-plugin` and
`react-native-kmp-facelink` (`tracking-adjacent`), `rust` (`core-tracking`), `captureIosApp`
(`internal-measurement`), `iosApp` (`sample`), and `tools/facelink_conformance`, `tools/calibration`
and `maestro` (`tooling`).

### Findings recorded at the baseline (no change made)

- `kmp-facelink-compose` declares an XCFramework that neither the publish matrix nor `Package.swift`
  ships; `kmp-facelink-capture` declares one too and is intentionally unpublished.
- The BOM constrains every published library module, candidates included, so removing a candidate is
  also a BOM change for consumers who import the BOM.
- `kmp-facelink-voice` and `kmp-facelink-llm` depend on `kmp-facelink-networking`; the networking
  module stays because VMC and iFacialMocap use it.
- `.github/workflows/ci.yml` runs `allTests`, `assemble` and Kover only for `kmp-facelink`, `-avatar`,
  `-actions`, `-voice` and `-llm`. Removing actions/voice/llm without adding retained modules to those
  lists would shrink CI coverage to core and avatar (relevant to #980).
- `scripts/setup-whisper-ios.sh` runs in the CI `api-check`, `test`, `coverage` and `build` jobs, in
  `deploy-docs.yml` and in both macOS publish jobs, only because `kmp-facelink-voice` (and
  `-pipeline`, which compiles voice's iosMain) needs the whisper.cpp cinterop.
- `kmp-facelink-llm` ships OpenAI, Anthropic and Gemini cloud clients (`OpenAiLlmClient.kt`,
  `AnthropicLlmClient.kt`, `GeminiLlmClient.kt` under `llm/internal/`) although
  `CLAUDE.md` lists cloud LLM fallback under Won't Do. Its `src/androidMain/jni/` llama.cpp sources
  are not referenced by an `externalNativeBuild` in the module build file.
- The C bridge's Live Link getter 0-fills channels the active tracker does not produce
  (`kmp-facelink-cbridge/README.md`), which loses the missing-versus-zero distinction at that
  legacy wire boundary.
- `publish-github-packages.yml` has no step that targets the `gradle-plugin` included build.

## Protected contracts

Any removal must leave these intact. Each lists its source files in the JSON, and the verifier fails
if one of them disappears.

| Contract | What must hold |
| --- | --- |
| `live-link-52-order` | ARKit Live Link Face 52-name order, mapped by name, never by ordinal |
| `bridge-legacy-blendshape-order` | Legacy `BlendShape.ordinal` `float[52]` order for Unity, React Native and the C bridge, fingerprinted by `BlendShapeWireSchema` |
| `head-transform-six-float` | `[pitch, yaw, roll, posX, posY, posZ]` and its documented units at the bridge |
| `sparse-blendshape-missing-vs-zero` | An absent shape is not a measured zero |
| `hand-body-holistic-apis` | Public hand, body and holistic tracker APIs |
| `unity-android-facade` | `FaceLinkUnityFacade` polling API used by the Unity plugin |
| `avatar-static-mouth-mappings` | Static VRM viseme mappings in `kmp-facelink-avatar`, independent of the voice module |
| `capture-privacy-boundary` | No biometric payloads or signing material in Git; signed run authorization gates capture |
| `tracking-recording-format` | Recording/playback types, data format and timing semantics (extract before removing actions) |
| `replay-conformance-format` | `facelink-observation-replay/1` and `facelink-observation-output/1` shared by Kotlin and Rust |
| `published-release-history` | Existing tags, packages and SwiftPM manifests stay untouched as the rollback point |

## Removal candidates

The full inbound-reference checklist for each candidate is `removal.inboundReferences` in the JSON:
every tracked file outside the candidate's own directory (and the exclusions above) that names its
artifact, package or framework, labelled with a surface (`build`, `distribution`, `ci`, `sample`,
`source`, `docs`, `tooling`). The verifier keeps that list complete and free of stale entries, so it
is the starting point of each deletion PR.

A valid deletion order, enforced by `removeAfter`: `kmp-facelink-pipeline` first; `kmp-facelink-llm`
and `kmp-facelink-voice` after the pipeline; `kmp-facelink-actions` after the pipeline and after the
recording extraction (#974); `kmp-facelink-interact` after actions. Completed removals leave this
table and are listed under [Removed modules](#removed-modules).

No candidate remains: all five were removed in this order (S03 pipeline, S04 llm, S05 voice, S06
actions, S07 interact) and are listed under [Removed modules](#removed-modules).

Each deletion PR also updates, in the same change: `settings.gradle.kts`, `publishableModules`,
`pomDescriptions`, Dokka aggregation, `validateModuleDependencies` and the `AGENTS.md` dependency tree
it checks, the BOM, the XCFramework matrix, `CANONICAL_ORDER`, API dumps, CI task lists, sample
dependency graphs, `scripts/test_sample_source_contract.py` exclusions, and this inventory. The
generated `Package.swift` changes on the next release; validate it against that release's assets.

## Migration log

### Removed modules

| Artifact | Removed by | Last coordinates | Replacement |
| --- | --- | --- | --- |
| `kmp-facelink-pipeline` | #975 S03 | `com.anotherball:kmp-facelink-pipeline`, Swift `KMPFaceLinkPipeline`, package `io.github.kmpfacelink.pipeline` | None |
| `kmp-facelink-llm` | #976 S04 | `com.anotherball:kmp-facelink-llm`, Swift `KMPFaceLinkLlm`, package `io.github.kmpfacelink.llm` | None |
| `kmp-facelink-voice` | #977 S05 | `com.anotherball:kmp-facelink-voice`, Swift `KMPFaceLinkVoice`, package `io.github.kmpfacelink.voice` | None (static VRM visemes stay in `kmp-facelink-avatar`) |
| `kmp-facelink-actions` | #978 S06 | `com.anotherball:kmp-facelink-actions`, Swift `KMPFaceLinkActions`, package `io.github.kmpfacelink.actions` | Recording/playback: `kmp-facelink-recording` (#974 S02); none for triggers and emotions |
| `kmp-facelink-interact` | #979 S07 | `com.anotherball:kmp-facelink-interact`, Swift `KMPFaceLinkInteract`, package `io.github.kmpfacelink.interact` | None |

The verifier fails when a removed module is still included, still has tracked files, or is named by
a tracked file outside its `historicalReferences` in the JSON (each with a reason). The committed
`Package.swift` is such a reference until the next release regenerates it.

Each entry below is one removal-series commit. Coordinates are `com.anotherball:<artifact>`; Swift
products come from the `KMPFaceLink*` XCFrameworks of the GitHub Release. Releases published before
an entry keep the removed artifacts and are the rollback point: pin the last release that carried a
module if you still need it.

### #974 S02 — recording/playback extracted to `kmp-facelink-recording`

| Before | After |
| --- | --- |
| `com.anotherball:kmp-facelink-actions` | `com.anotherball:kmp-facelink-recording` |
| `io.github.kmpfacelink.actions.record.TrackingRecorder` | `io.github.kmpfacelink.recording.TrackingRecorder` |
| `io.github.kmpfacelink.actions.record.TrackingSession` | `io.github.kmpfacelink.recording.TrackingSession` |
| `io.github.kmpfacelink.actions.record.TrackingPlayer` | `io.github.kmpfacelink.recording.TrackingPlayer` |
| `io.github.kmpfacelink.actions.record.record` / `play` extensions | `io.github.kmpfacelink.recording.record` / `play` |
| Swift `KMPFaceLinkActions` | Swift `KMPFaceLinkRecording` (first shipped by the next release) |

The declarations moved unchanged: same signatures, same in-memory `TrackingSession` format (an
ordered list of the original `FaceTrackingData` values; there is no file format), same timing
(consecutive timestamp differences divided by `speed`, a 1 ms floor for positive intervals, no delay
for zero or negative ones), and `TrackingRecorder` still drops frames whose `isTracking` is false and
stops accepting frames at `maxFrames` (0 means unlimited). Nothing records by default or persists
data. Callers change imports and add the new dependency; no source-compatibility facade was left in
`kmp-facelink-actions`. The new module depends only on `kmp-facelink` and `kotlinx-coroutines-core`.
`TrackingRecordingRoundTripTest` pins the record → session → replay behavior, including timestamps,
missing blend shapes, speed scaling, loop restart, cancellation, capacity and non-tracking frames.

### #975 S03 — `kmp-facelink-pipeline` removed

Deleted `kmp-facelink-pipeline/` (sources, tests, klib API dump, consumer ProGuard rules) and its
entries in `settings.gradle.kts`, `publishableModules`, POM descriptions, Dokka aggregation, detekt
source sets, the module dependency allowlist and `AGENTS.md` tree, the BOM, the XCFramework publish
matrix and `CANONICAL_ORDER`. No sample depended on it. Current module tables and API guides
(`README.md`, `AGENTS.md`, `ARCHITECTURE.md`, `llms.txt`, `llms-full.txt`, `docs/api-overview.md`,
`docs/publishing.md`, `docs/quick-start-integration.md`) and the `FaceTracker` KDoc no longer list it.
This is the ASR → LLM → TTS orchestration module only; `CameraPipelineHelper` and face-result
processing are unrelated and unchanged.

### #976 S04 — `kmp-facelink-llm` removed

Deleted `kmp-facelink-llm/` (cloud OpenAI/Anthropic/Gemini clients, on-device model registry,
download manager and inference backends, the Android llama.cpp JNI sources under
`src/androidMain/jni/`, the Apple Foundation Models bridge, tests and klib API dump) and
`docs/on-device-llm.md`, plus the module's entries in `settings.gradle.kts`, `publishableModules`,
POM descriptions, Dokka aggregation, detekt source sets, the module dependency allowlist and
`AGENTS.md` tree, the BOM, the XCFramework publish matrix, `CANONICAL_ORDER` and the CI `allTests`,
Kover and `assemble` lists. No sample depended on it, and no Gradle `externalNativeBuild` built the
JNI sources, so no native library or model download script leaves the build. The `litert` catalog
entry stays: `kmp-facelink` core uses LiteRT for tracking models. No version-catalog entry was used
only by this module. The architecture diagram in `ARCHITECTURE.md` also lost the pipeline row that
S03 left behind. `.claude/agents/build-runner.md` and `.claude/agents/module-explorer.md` still name
the module; they are agent configuration, recorded as historical references and left to the guidance
rewrite (S09).

### #977 S05 — `kmp-facelink-voice` removed

Deleted `kmp-facelink-voice/` (ASR, TTS clients, audio capture/playback, audio-driven lip sync, the
whisper.cpp cinterop definition, tests and klib API dump), `scripts/setup-whisper-ios.sh` and every
workflow step that ran it (CI `api-check`, `test`, `coverage` and `build` jobs, `deploy-docs.yml`,
both publish jobs), the whisper entries in `.gitignore`, the Android Voice screen
(`VoiceTrackingScreen.kt`, `VoiceTrackingStateHolder.kt`, `VoiceProviderComponents.kt`), its route in
`MainScreen`, the `VOICE` modes of the Android and shared `TrackingMode` enums, the Voice home card,
the Voice step of `maestro/mode_switch.yaml`, the `RECORD_AUDIO` permission (only the Voice screen
requested it) and `iosApp/FaceLink/VoiceTrackingView.swift` with its `project.yml` exclusion (the
file was never compiled, so `project.pbxproj` is unchanged). The module also left settings,
publication, POM, Dokka, detekt, the dependency allowlist and `AGENTS.md` tree, the BOM, the
XCFramework matrix, `CANONICAL_ORDER`, CI task lists and the module tables and API guides. The
publish jobs keep `macos-15` for the iOS klib and XCFramework builds.

Unchanged: the static VRM viseme mappings (`VrmVisemeMappings`, `VrmParameterMapper` visemes) in
`kmp-facelink-avatar` (protected contract `avatar-static-mouth-mappings`), the capture module and
its run authorization, the `INTERNET` permission (used by the sample's protocol output) and the
networking module, which VMC and iFacialMocap use.

### #978 S06 — `kmp-facelink-actions` removed

Deleted `kmp-facelink-actions/` (action system, built-in and stream triggers, emotion classifier,
tests and klib API dump) and `iosApp/FaceLink/ActionsTrackingView.swift` with its `project.yml`
exclusion (never compiled, so `project.pbxproj` is unchanged), plus the module's entries in
settings, publication, POM, Dokka, detekt, the dependency allowlist and `AGENTS.md` tree, the BOM,
the XCFramework matrix, `CANONICAL_ORDER`, CI task lists and the module tables and API guides.

Consumers moved to `kmp-facelink-recording`: the Android Actions screen became a recording-only
screen (`RecordingTrackingScreen.kt`, `RecordingTrackingStateHolder.kt`, `RecordingComponents.kt`)
under a new `RECORDING` mode in the Android and shared `TrackingMode` enums, the home card and
`maestro/mode_switch.yaml`; it records and summarises an in-memory session exactly as before, without
the emotion bars and trigger LEDs. `sampleShared` dropped its `api` dependency, and the INTERACT demo
lost its action feed (it keeps the mock event log until S07). The `FaceTracker` KDoc, `api-overview`
and `llms-full.txt` now show recording and core `HandGesture` reactions instead of `ActionSystem`;
`scripts/verify-sdk-documentation.py` requires the recording example and rejects `ActionSystem` in
the API overview, and its guards about the actions Wasm target were dropped with the module. The
current Wasm research note no longer names the module. `docs/extension-strategy.md` is marked as a
historical proposal.

Unchanged: core hand gesture classification (`HandGesture`, `TrackedHand.gesture`), blend shapes
including `CHEEK_PUFF`, the avatar mappings and `kmp-facelink-interact`, which S07 removes.

### #979 S07 — `kmp-facelink-interact` removed

Deleted `kmp-facelink-interact/` (stream event model, mock source, Twitch EventSub and YouTube Live
Chat clients, aggregator, effect parameters, tests and klib API dump), the shared INTERACT demo
(`InteractDemoScreen.kt`, `InteractDemoViewController.kt`), the `INTERACT` modes of the Android and
shared `TrackingMode` enums and the Swift `TrackingMode`, the Interact home cards (shared
`HomeScreen.kt`, iOS `HomeView.swift`), `CMPInteractDemoView` in `ContentView.swift` and the INTERACT
sections of the Android and iOS quick starts, plus the module's entries in settings, publication,
POM, Dokka, detekt, the dependency allowlist and `AGENTS.md` tree, the BOM, the XCFramework matrix,
`CANONICAL_ORDER`, the `sampleShared` dependency and the module tables and API guides. No Swift file
was added or removed, so `project.pbxproj` is unchanged. The layer diagram in `ARCHITECTURE.md` was
realigned.

Unchanged: `kmp-facelink-vmc`, `-ifm`, `-vts`, `-stream` and `-networking` (UDP sockets, mDNS),
which carry tracking output to other applications.

## Consumer search (2026-12-12)

Scope: GitHub REST code search (`/search/code`) with the repository owner's token, for each
candidate's Maven coordinate (`kmp-facelink-actions`, `-voice`, `-llm`, `-pipeline`, `-interact`),
Kotlin package (`io.github.kmpfacelink.<name>`) and Swift framework (`KMPFaceLinkActions`, `-Voice`,
`-Llm`, `-Pipeline`, `-Interact`). Every hit was in `rioX432/KMP-FaceLink` itself.

This is not evidence that the modules are unused. Unknown: repositories the token cannot read,
repositories or branches GitHub does not index, and binary consumers of the published GitHub
Packages artifacts or SwiftPM releases. The in-repository consumers (samples, C bridge, Unity and
React Native wrappers) are in the checklists; external consumers need separate confirmation before
any removal.

## Compatibility and rollout

1. Freeze the last release that carries the full SDK surface and verify Maven and SwiftPM
   resolution at that version. Existing tags and packages are the rollback point and are never
   modified.
2. Ship the extracted recording/playback module alongside `kmp-facelink-actions`, with a golden
   record → serialize → replay test proving identical timestamps and missing-data handling, and move
   sample and SDK callers to the new coordinate (#974).
3. Remove candidates one PR at a time in the order above. Each release notes the removed
   coordinates, Swift products and BOM entries; consumers that need a removed module pin the last
   release that carried it.
4. Verify packaged consumers (C bridge, Unity, React Native) and every protected contract above
   after each step.

## Research document classification (#963)

Every file in `docs/research/` now opens with a status line directly under its title:

```
> **Research status: historical** — classified 2026-12-12 (owner: rioX432, #963). ...
```

`scripts/verify-sdk-documentation.py` fails when a research file lacks that line, when its status is
not `current` or `historical`, when a file is classified `current` without being listed in
`CURRENT_RESEARCH_DOCUMENTS` (promotion is a reviewed code change), and when a current file uses a
phrase from `GUARANTEE_LANGUAGE` (for example "guaranteed", "production-ready", "always accurate",
"first-ever", "ARKit-quality").

- **Current (1):** `kotlin-wasm-web-target.md`. Its statements were re-checked against source at
  the baseline and corrected: `kmp-facelink-actions` has no `wasmJs` target, the Wasm trackers return
  `UNSUPPORTED` for smoothing, and the unverified browser-version and maturity table was replaced by
  a pointer to the Kotlin/Wasm documentation.
- **Historical (21):** all other files. They keep their original content as provenance; several
  contain dated readiness, performance or "first" statements that are not product claims.

### Proposed deletions (not performed; owner decision)

#963 allows deleting research with no reproducible value, while #973 and the 2026-12-12 roadmap
note ask to preserve research provenance. The conservative default is to keep every file as
historical. If the owner approves the module removals above, these files describe only removed or
Won't Do features and are deletion candidates:

| File | Reason |
| --- | --- |
| `litert-lm.md` | On-device LLM backend for `kmp-facelink-llm` |
| `gemini-nano-expression-enhancement.md` | LLM-driven expression changes (LLM module scope) |
| `neural-lip-sync.md` | Audio-driven lip sync for `kmp-facelink-voice` |
| `refel-emotion-recognition.md` | Emotion classification in `kmp-facelink-actions` |
| `beauty-filters-plugin-architecture.md` | Effect rendering, listed under Won't Do in `CLAUDE.md` |
