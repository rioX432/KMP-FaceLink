# Personal profile lifecycle and matched replay (#1042)

Status: internal, default-off research code. Nothing in the SDK creates a profile, and no public API, default or
API dump changed. The results below are synthetic and are not human qualification.

## What exists

`kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/calibration/PersonalProfile*.kt` (all `internal`):

| Piece | Behaviour |
|---|---|
| `PersonalProfileLifecycle` | Opt-in, bounded enrollment, validated atomic commit, last-good rollback, reset and opt-out, runtime binding, application with baseline fallback. Single-threaded. |
| `PersonalProfileEnrollment` | One attempt: a neutral take, then optional per-channel activation takes. Rejects observations from another session, epoch, processing revision or input geometry; stale or repeated timestamps; face loss (discards the current take); anything past the sample bound. |
| `PersonalProfileFitter` | Fits with the existing `PersonalFaceCalibration.fitArm` (no new arm), refuses estimator channels whose neutral baseline is at or above `NEUTRAL_BASELINE_CEILING`, and validates a bit-exact codec round trip and a restorable profile before anything can be committed. |
| `PersonalProfileBinding` | What a profile is valid for: enrollment identity, source, arm id and revision, preprocessing, estimator family, model hash, input resolution and orientation, mirroring, and the epoch's configuration fingerprint (platform, runtime, delegate, transforms, active shapes). Not session or epoch. |
| `PersonalProfileCodec` | Versioned text, one canonical spelling per record, SHA-256 over every byte before the hash line. No file, network or logging I/O. |

## Rules a consumer can rely on

- **Opt-in.** Enrollment, commit and import are refused until `optIn()`. `optOut()` withdraws consent and deletes
  every profile and enrollment; `reset()` deletes them but keeps consent.
- **Bounded and frozen.** An enrollment holds at most `MAX_ENROLLMENT_SAMPLES` observations and is released on
  commit, cancel or reset. A committed profile never changes from live observations: a held expression during use
  leaves both the profile hash and the output for the same input unchanged.
- **Atomic commit.** A refused commit leaves the current and last-good profiles exactly as they were. A successful
  commit makes the previous profile the last-good one.
- **Rollback.** `rollback()` restores the last-good profile; with none, it removes the profile, and output is the
  legacy uncalibrated baseline bit for bit. One level only.
- **Binding and fallback.** A profile applies only after `bindRuntime` to a context whose binding matches. Wrong
  identity, any differing context field (named in the snapshot), expiry, an input from another session or epoch,
  no face, a stale or repeated input identity, or a pipeline that already configures a `CALIBRATOR` transform
  (double calibration) yields the untouched baseline and a reason. No-face yields no values; absent channels stay
  absent.
- **Later sessions.** A profile exported in one session can be imported in a later session and re-validated against
  that session's context. Session and epoch are not part of the binding, so a later session of the same
  configuration may use it; a different camera resolution, model, runtime or mirroring may not.

## Persistence format and migration

Format version 1 (`kmpfl-personal-profile`): fixed-order `key=value` lines ending in `\n`; free text as hex UTF-8;
floats as the hex of their IEEE-754 bits; the last line is `sha256=<hex>` over all preceding bytes. Decoding rejects
any unknown key, reordering, truncation, extra byte, non-canonical spelling or hash mismatch.

Migration semantics: a reader that meets another version returns `UNSUPPORTED_VERSION` and keeps its current state;
the consumer falls back to the baseline and re-enrolls. A revision that is not newer than the committed one is
refused (`STALE_REVISION`). A future format must use a new version number and must not reinterpret version 1
fields. The text holds per-channel neutral and span values derived from a person's face; it is biometric-derived data
and must stay local, out of logs, crash reports, analytics and account sync.

## Matched synthetic replay

```bash
./gradlew :kmp-facelink:personalProfileReplay [-PpersonalProfileReplayOutput=<report.md>]
```

The report (default `kmp-facelink/build/personal-profile-replay/report.md`) runs every arm that exists on master
(none, the #1026 neutral-only and power-curve arms, and the default neutral+activation linear arm of #1019/#1020)
through the production lifecycle with identical enrollment frames per protocol (1 s, 30 s, 90 s; reported
separately), exports, imports into a fresh lifecycle for a later session of the same configuration, and scores the
same later-session frames. Cohorts (varied, already accurate, held-neutral enrollment negative) and strata (rest,
blink, wink, speech, held expression, neutral drift) are reported separately, with a predeclared decision rule.

The generator's estimator model (per-side rest offset, gain and curvature) favors arms that correct offset and gain
by construction, so a pass would only show that the plumbing works on this generator. On the current generator no
arm passes the predeclared rule: every committed arm loses to the baseline for at least one person in the held
expression stratum, and the neutral ceiling catches a held jaw only when the estimator reports it at or above the
ceiling. No default is promoted.

## Evidence gates not met here

| Gate | Status |
|---|---|
| Independent later-session human comparison (days, lighting, camera, eyeglasses, asymmetry) | NOT_RUN: needs authorized human data |
| Constrained geometry-enrollment arm (aperture neutral eye/lip shape) | NOT_RUN: a synthetic landmark generator would decide the outcome |
| Tiny personal residual or neural adapter | NOT_RUN, no-go: no training authorized; no mock adapter |
| Test-time (live) updates | Not implemented: profiles are frozen |
| Device latency, thermal and storage | NOT_RUN: JVM only; the report gives profile text bytes and enrollment duration |
