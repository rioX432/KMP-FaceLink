# Personal profile lifecycle and matched replay (#1042)

Status: internal, default-off research code. Nothing in the SDK creates a profile, and no public API, default or
API dump changed. The results below are synthetic and are not human qualification.

## What exists

`kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/calibration/PersonalProfile*.kt` (all `internal`):

| Piece | Behaviour |
|---|---|
| `PersonalProfileLifecycle` | Opt-in, bounded enrollment, validated atomic commit, last-good rollback, reset and opt-out, runtime binding, application with baseline fallback. Single-threaded. |
| `PersonalProfileEnrollment` | One attempt: a neutral take, then optional per-channel activation takes. Rejects observations from another session, epoch, processing revision or input geometry; stale or repeated timestamps; face loss (discards the current take); anything past the sample bound. |
| `PersonalProfileFitter` | Fits with the existing `PersonalFaceCalibration.fitArm` (no new arm), refuses estimator channels whose neutral baseline is at or above `NEUTRAL_BASELINE_CEILING` or, for neutral+activation arms, at or above `HELD_EXPRESSION_RATIO_THRESHOLD` of the person's own activation anchor (see the pre-registered check below), reports a held-expression status per fitted channel, and validates a bit-exact codec round trip and a restorable profile before anything can be committed. |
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
./gradlew :kmp-facelink:personalProfileReplay [-PpersonalProfileReplayOutput=<report.md>] \
  [-PpersonalProfileReplaySeed=<int>]   # default: the original, exploratory seed 1042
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
expression stratum. The held-expression gate is the pre-registered check below: the ceiling plus, for
neutral+activation arms, a ratio to the person's own activation. No default is promoted.

## Pre-registered held-expression check

Written and committed before any evaluation of the rule below (owner decision on #1046: judge a held expression
against the same person's own expression level instead of one population-wide neutral ceiling). Work order:
(1) this pre-registration, (2) neutral-only arms report `NOT_DETECTABLE`, (3) a wider synthetic fixture,
(4) one evaluation on a fresh seed, reported as it comes out. Nothing below may be tuned after step 4.

### Why

`NEUTRAL_BASELINE_CEILING = 0.5` refuses a channel only when its neutral baseline reaches half the estimator range.
On the existing replay (seed 1042) it left 24 of 48 held-jaw cases unrefused: the generator's curvature compresses a
held jaw of 0.6 below 0.5 for two of the four held persons. A neutral value alone cannot separate a held expression
from a high genuine rest.

### Rule

- **Statistic.** For each estimator channel the existing `fitArm` fitted, `b` is the neutral baseline (upper median of
  the neutral take) and `s` the span stored in the profile range. For a neutral+activation arm the upper anchor
  `a = b + s` is the activation take's 20th percentile, so the per-channel ratio is `r = b / a`. Because `fitArm`
  keeps only spans above its minimum and estimator values are in 0..1, `a > 0` always.
- **Threshold.** `HELD_EXPRESSION_RATIO_THRESHOLD = 0.45`. The channel is refused as
  `HELD_EXPRESSION_AS_NEUTRAL` when `r >= 0.45` (a tie refuses, as for the ceiling).
- **Ceiling.** `NEUTRAL_BASELINE_CEILING = 0.5` stays a hard upper bound for every estimator arm: `b >= 0.5` refuses
  whatever `r` is. A channel is refused when either test fires.
- **No activation sample (neutral-only arms).** The upper anchor is the estimator's declared maximum, not the
  person's activation, so `r` is not computed. Only the ceiling applies; a channel below it is reported as
  `NOT_DETECTABLE`, never as passed. The activation frames that such an arm does not fit are not read either.
- **Aperture source.** MediaPipe aperture geometry has no declared zero or scale (eyelid apertures are negated
  distances), so neither test applies and every channel is `NOT_DETECTABLE`.
- **Reporting.** Every channel with a fitted range gets a status: `DETECTED` (refused by either test),
  `NOT_DETECTED` (ratio computed, both tests below their bound) or `NOT_DETECTABLE`. A channel without a fitted range
  (`INSUFFICIENT_RANGE`) has nothing to check and no status. The status is a commit-time result and is not persisted.

### How the threshold was chosen (honest disclosure)

The value was chosen **after** looking at exploratory numbers on the existing seed 1042, for the activation arms'
P30s and P90s protocols. A read-only analysis reported held-jaw ratios of 0.564..0.765 and at most 0.328 for every
honest channel; re-computed here, the held-jaw range is confirmed (0.5637..0.7652) but the largest honest ratio is
0.3711 (a blink channel of a held-neutral person; 0.3284 over the varied and accurate cohorts only). 0.45 is a round
value inside the gap 0.371..0.564. Because the value saw seed 1042, seed 1042 cannot confirm it.

The generator's own ranges (rest 0.02..0.30, gain at least 0.45, curvature 0.6..1.6) allow an honest ratio up to
about 0.40 and a held jaw of 0.6 down to about 0.45, and a held truth below 0.5 with strong curvature can look like an
ordinary rest. Misses near the threshold are therefore expected and will be reported, not tuned away.

### Confirmation (fixed before running)

- **Fresh seed: 970690**, drawn at random once and checked absent from the repository before this commit. It is
  run exactly once after steps (2) and (3); the seed 1042 result is reported next to it.
- **Fixture extension (step 3).** Existing cohorts and their generation stay unchanged (a test pins a SHA-256 over
  every existing model and frame, rounded to 1e-6 because JVM math can differ by an ulp between x86_64 and arm64; the
  same hash comes out of the commit before the panel was added). A separate held-expression
  panel, generated from its own random stream of the same seed with the same estimator model ranges, enrolls one of
  two three-channel groups so the 1 s / 30 s / 90 s protocols keep their durations and fit the sample bound:
  `eyeBlinkLeft, eyeBlinkRight, jawOpen` or `mouthSmileLeft, mouthSmileRight, cheekPuff`. Held truth through the
  whole neutral take only: both eyes 0.4 and 0.7, left eye only 0.45, jaw 0.3, both smiles 0.35 and 0.6, left smile
  only 0.45, cheek puff 0.4 and 0.75; three persons each, plus six honest persons per group.
- **Counted cases.** Over the existing replay cohorts (the held-neutral jaw) and the panel together, a held case is
  one held channel of one person under one protocol and arm; an honest case is any other enrolled channel. A held case is **caught** when the channel is not in the committed profile (any refusal);
  it is a **miss** when it is committed. An honest case is **wrongly refused** when it is refused as
  `HELD_EXPRESSION_AS_NEUTRAL`.
- **PASS** if and only if, on the fresh seed: zero misses among held cases of neutral+activation arms with activation
  takes (P30s, P90s), and zero wrongly refused honest cases in any arm or protocol. Otherwise **FAIL**. Neutral-only
  held cases that the ceiling does not catch are reported as `NOT_DETECTABLE` counts and are not a pass.

### Result (reported as it came out; nothing tuned afterwards)

Both runs at source revision `dc1ea35` (the commit that added the panel, before this result was written), with
`./gradlew :kmp-facelink:personalProfileReplay -PpersonalProfileReplaySeed=<seed>`. The fresh seed was run once.

| Seed | Held misses, neutral+activation P30s/P90s | Honest refused as held (all arms) | Verdict |
|---|---|---|---|
| 1042 before this check (ceiling only) | 24 of 48 held-jaw cases unrefused (all arms; panel did not exist) | 0 jaw (only jaw was reported) | not pre-registered |
| 1042 (exploratory seed, threshold chosen on it) | 42 of 258 | 0 of 2010 | **FAIL** |
| **970690 (fresh, confirmation)** | **30 of 258** | **0 of 2010** | **FAIL** |

- Existing held-neutral cohort (jaw 0.6): all 24 neutral+activation P30s/P90s cases refused on both seeds (the
  ceiling alone left 12 of them). Neutral-only arms: 12 of 24 refused by the ceiling, the other 12 reported
  `NOT_DETECTABLE`. P1s activation arms make no profile (as before).
- Every miss is a held truth below 0.5, and misses come per person (both protocols, all three activation arms).
  Seed 970690: both eyes 0.4 (6 left, 12 right), left eye 0.45 (6), jaw 0.3 (6); every smile, cheek-puff and
  held-0.6/0.7/0.75 case was caught. Seed 1042: jaw 0.3 (12), both smiles 0.35 (6 + 6), left smile 0.45 (6), cheek
  puff 0.4 (12); every eye case was caught.
- No honest channel was refused as held on either seed, so the threshold did not cost any honest profile here.
- Neutral-only arms caught only what the ceiling catches; every other held case there is counted as
  `NOT_DETECTABLE`, as pre-registered.

Reading: the person-relative ratio catches every held expression of 0.6 and above in this generator, and some below
0.5, but a held truth below 0.5 with strong estimator curvature produces a neutral/activation ratio that overlaps
honest rest. The pre-registered PASS criterion is not met on the fresh seed. Report SHA-256 (rendered file):
seed 1042 `85d87a40…ac973`, seed 970690 `3e0c5c68…48951`; generator configuration SHA-256 seed 1042
`e18a652b…5d54a`, seed 970690 `28e5ff71…65833`.

## Evidence gates not met here

| Gate | Status |
|---|---|
| Independent later-session human comparison (days, lighting, camera, eyeglasses, asymmetry) | NOT_RUN: needs authorized human data |
| Constrained geometry-enrollment arm (aperture neutral eye/lip shape) | NOT_RUN: a synthetic landmark generator would decide the outcome |
| Tiny personal residual or neural adapter | NOT_RUN, no-go: no training authorized; no mock adapter |
| Test-time (live) updates | Not implemented: profiles are frozen |
| Device latency, thermal and storage | NOT_RUN: JVM only; the report gives profile text bytes and enrollment duration |
