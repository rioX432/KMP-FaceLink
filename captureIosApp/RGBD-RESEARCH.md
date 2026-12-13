# RGB-D research capture and replay (opt-in, default-off)

This path exists so that one authorized acquisition can later be replayed three separate ways:
stored ARKit observations, a new RGB-only inference, and an RGB-D candidate. It is not part of the
normal `IOS_REGISTERED_COEFFICIENT_17_V1` study, which stays `COEFFICIENTS_ONLY_V1` and never saves
images. Nothing here authorizes human capture, upload or training.

## What is in source

All of it is common Kotlin in `kmp-facelink-capture` and is exercised only by synthetic tests.

| Piece | Source | State |
|---|---|---|
| Storage profile `RESEARCH_RGBD_V1`, pixel semantics `RESEARCH_SOURCE_LOSSLESS` | `CaptureStorageProfile.kt` | Source + synthetic tests |
| Protocol `IOS_RESEARCH_RGBD_17_V1` (registered-17 order, internal factory only) | `CaptureStudyProtocol.kt` | Source + synthetic tests |
| Signed research authorization, checked before storage or reopen | `ResearchRgbdAuthorization.kt`, `captureApp/REVIEW-AUTHORIZATION.md` section 4 | Source + synthetic tests; no platform verifier or key |
| Per-frame RGB and depth schema, hash-bound manifest | `ResearchRgbdSchema.kt` | Source + synthetic tests |
| All-or-nothing recorder (caps, epochs, cancel, partial write) | `ResearchRgbdTakeRecorder.kt` | Source + synthetic tests against an in-memory store |
| Authorized reader and replay accounting | `ResearchRgbdTakeReader.kt`, `ResearchRgbdReplay.kt` | Source + synthetic tests |
| File-backed store, ARKit/AVFoundation recorder, P-256 verifier | none | NOT_RUN: not implemented |

### Per accepted RGB frame

Original pixel format and planes (row padding kept) or a lossless canonical copy; source size,
intrinsics with their reference size, orientation, mirroring and crop; capture, submission and anchor
times from one monotonic clock domain; session ID, frame sequence and analysis-frame join key; the
ARKit observation, with anchor presence and `isTracked` stored separately and sparse coefficients.

### Per depth map

Its own capture time and sequence (depth arrives at its own rate and may be absent, as Apple documents
for `ARFrame.capturedDepthData`), dimensions and stride, depth (meters) or disparity (1/meters),
float16 or float32 samples, orientation, mirroring, registration to RGB, calibration and extrinsics
when supplied, a binary validity mask, the filtered flag, accuracy and quality when supplied, and an
optional confidence plane. A pixel marked valid must hold a finite positive sample. Invalid pixels
are stored as supplied and never read. Missing depth is never zero-filled or interpolated.

### Replay

`ResearchAlignmentPolicy` is explicit. `fromMeasuredClocks` sets it to half the shorter median
inter-frame period measured from the take itself, and returns nothing when a stream has fewer than two
frames. Each depth map pairs with at most one RGB frame. A pair with unregistered depth or a mirror or
orientation mismatch is excluded from the RGB-D candidate and counted. The report holds only counts
and clock statistics: matched pairs, RGB frames without depth, unmatched depth, exclusions, anchor
absent/untracked/tracked, submission-minus-capture overhead, late-epoch rejections, and a RUN or
NOT_RUN status per stream. It has no accuracy field, because a research take has no independent
ground truth. Stored ARKit output is re-read, not re-executed.

## Capability table

| Path | Replays sensor input | Replays stored observation | Status |
|---|---|---|---|
| Stored ARKit observation from a research take | No | Yes | Source + synthetic tests only |
| New RGB inference over stored RGB planes | Yes (stored pixels) | No | Seam only; no estimator wired; NOT_RUN |
| RGB-D candidate over matched stored pairs | Yes (stored pixels and depth) | No | Seam only; no candidate exists; NOT_RUN |
| Apple ARSession recording/replay | Unknown | Unknown | NOT_RUN: needs a device and Xcode; not attempted here |
| Command-line ARSession replay | Unknown | Unknown | NOT_RUN |
| Simulator | No ARKit face tracking | No | NOT_APPLICABLE |
| A screen showing a face to the front camera | RGB optical path only | No | Not valid TrueDepth geometry |

"Unknown" stays unknown until someone runs the bounded feasibility on a real device and records the
result. It is never counted as a pass.

## Manual steps for a later authorized device run

1. Obtain a signed `PRODUCTION` research authorization as in `REVIEW-AUTHORIZATION.md` section 4,
   covering rights, Apple Face Data restrictions, storage, retention and access, before recording.
2. Implement and review the platform pieces this source leaves out: a file-backed `ResearchTakeStore`
   that publishes by same-volume rename inside the capture root, a P-256 verifier for the reviewed key,
   and an ARKit recorder that copies `capturedImage` planes and `capturedDepthData` with
   `capturedDepthDataTimestamp`, without converting or resizing either.
3. Record one short take on an authorized device and reopen it only through `ResearchRgbdTakeReader`.
4. Check the replay report's matched, missing and visibility counts against the capture, then compare
   stored ARKit observations with an independent RGB inference on matched frames only.
5. Keep payloads in the app container. Do not log, upload or attach them to review packets; only the
   aggregate report may leave the device.
