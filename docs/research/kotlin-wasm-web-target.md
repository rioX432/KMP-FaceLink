# Kotlin/Wasm Web Target for Browser-Based Tracking

> **Research status: current** — classified 2026-12-12 (owner: rioX432, #963). Statements below were checked against source at commit 28575e9; documentation CI rejects unsupported outcome phrases in this file. It describes implementation availability only, not measured qualification.

## Status

**Experimental.** Face, hand and body tracking are implemented through MediaPipe Tasks Vision JS
interop (`MediaPipeWasmFaceTracker`, `MediaPipeWasmHandTracker`, `MediaPipeWasmBodyTracker` in
`kmp-facelink/src/wasmJsMain/kotlin/io/github/kmpfacelink/internal/mediapipe/`). Known gaps in
source:

- Holistic tracking: `HolisticTrackerFactory.wasmJs.kt` returns `NoOpHolisticTracker`.
- Smoothing: the Wasm face, hand and body trackers keep no smoothing state; `updateSmoothing` and
  `resetSmoothing` return `TrackerOperationStatus.UNSUPPORTED`.
- Monocular depth estimation: implemented only under `kmp-facelink/src/androidMain/.../internal/depth/`.

This repository has no browser accuracy, latency or compatibility qualification results for these
trackers. Browser and runtime requirements follow the
[Kotlin/Wasm documentation](https://kotlinlang.org/docs/wasm-overview.html) for the Kotlin version
pinned in `gradle/libs.versions.toml`.

## Modules with a `wasmJs` target

| Module | Source evidence | Notes |
|---|---|---|
| `kmp-facelink` | `wasmJs { browser() }` in `kmp-facelink/build.gradle.kts` | Face/hand/body trackers via MediaPipe JS; holistic is a no-op |
| `kmp-facelink-avatar` | `wasmJs { browser() }` in `kmp-facelink-avatar/build.gradle.kts` | Common code only |

Every other library module declares no `wasmJs` target in its build file, including
`kmp-facelink-actions`. `kmp-facelink-stream` and `kmp-facelink-vts` are JVM-only.

## wasmJs actual implementations (kmp-facelink core)

- `PlatformContext` — empty class (no browser context needed)
- `PlatformLock` — no-op (single-threaded)
- `currentThreadId()` — returns `1L`
- `FaceLinkLogger` — delegates to the browser console
- `FaceTrackerFactory`, `HandTrackerFactory`, `BodyTrackerFactory` — return the MediaPipe JS trackers
- `HolisticTrackerFactory` — returns the `NoOpHolisticTracker` stub
- `WebGpuCapability` — detects the available GPU backend (WebGPU / WebGL / none) and a WebNN
  device type, and chooses the MediaPipe delegate from the backend

## How the trackers run

1. `js()` inline functions in `*BridgeDetection.kt` and `*BridgeInitializer.kt` form a thin bridge
   to the MediaPipe Tasks Vision JS API; `MediaPipeBridge.kt` declares the opaque JS handle types.
2. The browser camera is acquired with `navigator.mediaDevices.getUserMedia()`.
3. Each frame is processed with `detectForVideo()` after `awaitAnimationFrame()`, which wraps
   `window.requestAnimationFrame` (`JsCoroutineUtils.kt`).
4. Results are mapped to the common data types by `WasmResultMapper`, `WasmHandResultMapper` and
   `WasmBodyResultMapper` and emitted through Kotlin Flow.

**Host page requirement:** the page must set `globalThis.__faceLinkVision` to the loaded
`@mediapipe/tasks-vision` module before a tracker starts (documented on each tracker class).

## Build commands

```bash
./gradlew :kmp-facelink:compileKotlinWasmJs
./gradlew :kmp-facelink-avatar:compileKotlinWasmJs
./gradlew :kmp-facelink-avatar:wasmJsBrowserTest
```

## Unscheduled ideas (not a roadmap commitment)

The original research listed further browser work: a WebSocket-based path for VTube Studio and
the tracking stream, a WebSocket bridge for UDP-only protocols, and Web Speech/Web Audio/LLM
integrations. None of these is implemented or scheduled; tracking-scope decisions are recorded in
[the tracking-only migration inventory](../migration/tracking-only.md).

## References

- [Kotlin/Wasm documentation](https://kotlinlang.org/docs/wasm-overview.html)
- [Kotlin/Wasm interop with JavaScript](https://kotlinlang.org/docs/wasm-js-interop.html)
- [MediaPipe solutions guide (Web)](https://ai.google.dev/edge/mediapipe/solutions/guide#web)
