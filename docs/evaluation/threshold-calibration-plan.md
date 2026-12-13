# Threshold calibration plan

Status: **draft, nothing run.** No person has been recorded with this plan. Every item that needs a
device, a participant, a reference measurement or an owner decision is marked `NOT_RUN`, `BLOCKED` or
`OWNER DECISION`. The values below are the provisional ones in the open pull requests; this document
says what data would replace or bound them and how, not what they should become.

It covers:

- the provisional evaluation thresholds of #1045 (`tools/facelink_evaluation/protocols/face-quality-protocol-v2.json`
  on `claude/facelink-evalx-1213`);
- the provisional personal-profile thresholds of #1046 (`PersonalProfileFitter`,
  `PersonalProfileLifecycle` and `PersonalReplayComparison` on `claude/facelink-profile-1213`);
- the capture-gate defaults this plan's own recording protocol introduces;
- the operator runbook for that recording protocol on Android and iOS.

## 0. Scope: a minimal pilot, not a population study

This plan is sized for what can actually be recorded: **the owner alone (optionally one to three more
people), on two device models, over eight days.** It is done in three stages:

1. **Synthetic data** validates the logic and the tools (section 2).
2. **A single-person pilot** measures same-input variation, a sample-size bound and cross-day drift
   (section 3).
3. **Population-dependent values** move to person-relative judgements where possible; whatever stays
   population-wide stays provisional, with an explicit safety margin and a "valid for these N
   people / devices only" label (section 4).

The #1045 v2 requirement of at least 12 independent participants (`minimum_independent_participants`)
stays the requirement for any **population claim** (a score or threshold stated for people in
general). It is not a prerequisite for this pilot, and nothing the pilot produces may be reported as
a population value.

## 1. What the calibration recording can and cannot measure

The recording protocol is `THRESHOLD_CALIBRATION_COEFFICIENT_11_V1`
(`CaptureStudyProtocol.thresholdCalibration11()`), coefficient-only (`COEFFICIENTS_ONLY_V1`, no
pixels stored):

| Slot | Scenario | Purpose |
|---|---|---|
| 1, 6, 11 | `NEUTRAL` | per-channel noise floor, neutral baseline, within-session drift (start / middle / end) |
| 2, 7 | `JAW_OPEN` | trial-to-trial variance of a held expression (2 takes x 2 holds = 4 holds) |
| 3, 8 | `SMILE` | same |
| 4, 9 | `CHEEK_PUFF` | same |
| 5 | `BLINK` | eye channels, event timing (goal-driven, up to 30 s) |
| 10 | `HEAD_TURN` | pose range, frontality exemption (goal-driven, up to 30 s) |

Scripted maximum: 9 x 22 s + 2 x 32 s = 262 s of takes per session, plus alignment and rests.

Each published take carries `take.json` (schema 5, unchanged) and a `take-condition.json` sidecar
(`facelink-take-condition/1`) bound to the exact `take.json` bytes by SHA-256. The sidecar records the
device model and OS version, camera facing, the operator-given day and session index, the start-gate
state (frontality, sharpness and whether sharpness was observed), a summary of frame luma in the scored
spans, and the post-take quality report (measured fps, frame-interval SD, longest gap, face-present
fraction, face-loss runs, frontal fraction, verdict and reasons).

What this gives, for each recorded person and device:

- estimator coefficient noise and repeatability, per channel and per day;
- tracking availability and timing (fps, gaps, face loss) under a written quality bar;
- cross-day drift of the same person on the same device.

What it cannot give:

- **any millimetre or degree truth.** #1045's continuous signals are `truth_source:
  calibrated_geometry` (eye and lip aperture in mm, head yaw in degrees) or
  `independent_human_annotation` (cheek-puff intensity). ARKit is a comparator only
  (`arkit_is_ground_truth: false`). A coefficient is not an aperture, and `unit_conversion` is
  `refused` in v2. So every #1045 threshold in millimetres stays `BLOCKED` on a calibrated millimetre
  reference that is out of scope here (calibrated RGB-D such as #1036, or the #1045 annotation
  handbook process);
- the error of an estimator against truth, which #1046's MAE thresholds are defined on;
- **variation between people.** With one person, between-person spread is unobserved, not zero.

The recording therefore supplies the **noise side** of each derivation (how much an unchanged system
moves between repetitions of the same person), and a reference measurement, where one is needed,
supplies the **error side**.

ARKit (iOS) and MediaPipe Face Landmarker (Android) are different estimators. Values from the two
device models are reported separately and never pooled.

## 2. Stage 1: synthetic data

Synthetic takes are generated with a known distribution (for example a fixed per-channel noise SD,
a fixed hold level, a fixed drift). They answer whether the **logic and the tools** are right:

- the capture side: gate and hint ordering, post-take quality verdicts and reasons, the sidecar's
  hash binding, per-day/session roots, and the replay export (all covered by the `kmp-facelink-capture`
  common tests and `tools/facelink_conformance/tests/test_calibration_take_export.py`);
- the analysis side: that each derivation in section 3.1 recovers the parameter the generator was given
  (known-answer test), refuses absent channels instead of reading them as 0, and is deterministic for
  a fixed seed.

What synthetic data **cannot** answer: how real people vary, how a real estimator responds to a real
face, light or device, or whether a threshold is right for users. A derivation run on synthetic data
returns the generator's own distribution; agreement shows the tool works, not that the value is
right.

Status: capture-side tests exist and pass in the JVM harness. The analysis tool that computes the
section 3.1 quantities from recorded takes does not exist yet (`NOT_RUN`, follow-up); it must get its
synthetic known-answer tests before any recorded session is analysed.

## 3. Stage 2: single-person pilot

### 3.1 Derivation methods

Defined once, referred to by name. "Steady span" means the part of a `NEUTRAL` span or a hold after
the pre-roll, restricted to the post-take check's scored window.

- **Noise floor:** for one channel, person and device, the SD of the coefficient over the steady span
  of a `NEUTRAL` take. Reported as the upper median and the maximum over that person's neutral takes
  (3 per session). With one person this is that person's noise floor, not a population percentile.
- **Trial-to-trial SD:** for one expression, person and device, the SD of the hold means over all
  holds (2 takes x 2 holds per session).
- **2 x trial-to-trial rule:** a meaningful improvement must be at least twice the trial-to-trial SD of
  the quantity being compared, so that a no-op change cannot pass by repetition noise alone; a
  non-inferiority margin must be at least the trial-to-trial SD, so that a no-op change does not fail
  by repetition noise alone. Where a provisional value violates either side for the recorded person,
  it is reported as unsupported, not silently changed. With one person this gives a **lower bound**
  only: other people can only add variance.
- **Sample-size bound (repetitions):** the precision of an SD estimated from n independent trials.
  Under a normal model the 95 % confidence interval of the SD is s times the factors below
  (chi-square, n - 1 degrees of freedom):

  | Trials n | Lower factor | Upper factor |
  |---|---|---|
  | 4 (one session) | 0.566 | 3.729 |
  | 8 | 0.661 | 2.035 |
  | 12 | 0.708 | 1.698 |
  | 16 (four sessions) | 0.739 | 1.548 |

  So one session's four holds can understate the true trial-to-trial SD by a factor of up to about 3.7,
  and four sessions narrow that to about 1.5. The two holds of one take are not independent, and
  sessions on different days add day effects, so these factors are optimistic; the pilot reports the
  session-to-session spread of the estimate next to them. This bounds **repetitions per person**. It
  says nothing about how many **people** a population claim needs: that depends on between-person
  variance, which one person cannot measure.
- **Cross-day drift:** for one person and device, the difference between the day-d and day-1 session-1
  per-channel neutral baseline (upper median of the steady neutral span), for the day-1 session-2,
  day-2 and day-8 sessions.

### 3.2 Schedule

`OWNER DECISION`, proposed:

- **People:** the owner; optionally one to three more people. Any additional person needs the owner's
  separate authorization and their own consent; their data stays local like the owner's.
- **Devices:** two device models (for example one Android phone and one iPhone, or two Android
  models). Device model is recorded in every sidecar; results are per device.
- **Sessions per person and device:** day 1 session 1, day 1 session 2 (same day, at least 30 minutes
  apart), day 2 session 1, day 8 session 1. Four sessions of about 5 minutes of takes each (about 10
  minutes with alignment and rests), so eight sessions and about 80 minutes per person in total.
- Per device this yields 12 neutral takes and 16 holds per expression per person.
- Lighting and eyewear recorded by the operator in the session log, outside the take files, and kept
  the same across sessions where possible.

| Question | Sessions used | Result |
|---|---|---|
| Same-input variation (noise floor, trial-to-trial SD) | all four | per person and device |
| Sample-size bound | all four, cumulative 4 -> 8 -> 12 -> 16 holds | precision of the SD estimate |
| Same-day repeatability | d1-s1 vs d1-s2 | within-day drift |
| Cross-day drift, expiry indication | d1-s1 vs d2-s1 and d8-s1 | indication only (one person) |

Replaying one recorded take twice through the same build (#1043's same-input replay harness) measures
the pipeline's own determinism without a person; it complements, and does not replace, the repeated
human sessions.

## 4. Stage 3: person-relative judgements and provisional population values

Where a threshold compares a person against a fixed population-wide number, the preferred fix is to
compare the person against themselves. The main case is #1046's neutral ceiling: the change to judge
a neutral baseline against the same person's own expression level, rather than against a fixed 0.5,
is being done separately on #1046's branch (`claude/facelink-profile-1213`) and is **not** implemented
here. The calibration protocol's held-expression slots supply exactly that per-person expression level.

Any value that stays population-wide after that:

- stays **provisional**;
- carries an explicit **safety margin** away from the region where the pilot saw a conflict (proposed
  default, `OWNER DECISION`: at least three times the recorded noise floor of the channel, on the safe
  side of the decision);
- carries a label **"valid for these N people / these device models only"**, listing them, until the
  12-participant v2 minimum is met for a population claim.

## 5. Per-threshold status

Columns: what **one person** (two devices, the section 3.2 schedule) can determine; what stays
**indicative**; what stays **BLOCKED**. Every row is `NOT_RUN`.

### 5.1 #1045 evaluation thresholds (protocol v2 draft)

| Threshold | Meaning and unit | One person can determine | Stays indicative | BLOCKED |
|---|---|---|---|---|
| `eye_aperture_*` MAE `meaningful_improvement` 0.3 | MAE reduction of palpebral aperture vs calibrated reference, mm | Estimator repeatability in coefficient units on `neutral`, `blink`, `head_turn` (noise side only) | Nothing in mm | The value itself: no calibrated mm reference |
| `eye_aperture_*` MAE `non_inferiority_margin` 0.2 | Largest tolerated MAE increase, mm | Same | Nothing in mm | The value; also must be resolvable against the reference's own repeatability (v2 `max_reference_uncertainty` 0.5 mm per sample) |
| `eye_aperture_*` `peak_amplitude_error` margin 0.05 | Relative error of blink peak amplitude, fraction | Repeat-blink amplitude spread in coefficient units | Whether 0.05 exceeds that spread, as a lower bound | The error side: needs the reference |
| `lip_aperture` MAE margin 0.5 | MAE increase of inner-lip aperture, mm | Jaw-open hold repeatability in coefficient units | Nothing in mm | The value: no calibrated mm reference |
| `eye_aperture_*` `coverage` margin 0.02, floor 0.9 | Fraction of reference-eligible time with a usable estimate | Session-to-session coverage difference of an unchanged build (face-present fraction, longest gap per take) per device | The floor: one person's coverage says little about people who track worse (glasses, skin tone, face shape); provisional with margin and label | - |
| `continuous_scoring.stale_after_ms` 200, `max_hold_ms` 50 | Age at which an estimate is unusable; zero-order-hold limit | P99 frame interval and longest gaps per device model (mostly a device property): `stale_after_ms` must exceed the P99 interval, `max_hold_ms` should cover the median interval (about 33 ms at 30 fps) | Valid for the two recorded device models only | - |
| `minimum_independent_participants` 12 | Smallest participant count for a score | Nothing: one person cannot measure between-person variance | - | Stays the population-claim requirement; not set by this pilot |

What stays a human decision: whether a mm improvement of a given size matters to users at all (the
meaningful improvement is a product judgement, bounded below by noise, not derived from it); which
device profiles are in scope; whether a stratum with too few participants blocks the decision
(`require_all_strata_sufficient`).

### 5.2 #1046 personal-profile thresholds

| Threshold | Meaning and unit | One person can determine | Stays indicative | BLOCKED |
|---|---|---|---|---|
| `NEUTRAL_BASELINE_CEILING` 0.5 | Highest upper-median neutral baseline of a coefficient accepted as rest; at or above it the channel is refused as a held expression. Coefficient units (0..1) | That person's genuine-neutral baselines (slots 1, 6, 11) vs their held-expression baselines (slots 2-4, 7-9), per channel and device; whether 0.5 separates them for that person | Any fixed population ceiling. Preferred: the person-relative comparison on #1046's branch (section 4). If a fixed ceiling remains: provisional, safety margin, label | - |
| `MAX_ENROLLMENT_SAMPLES` 3 000 | Bound on enrollment samples across all takes (90 s at up to 33 fps) | Measured fps per device model (sidecar) x longest enrollment duration; whether fitted ranges on the first k samples change by less than `NON_INFERIORITY_MARGIN` (0.01) before the bound, for that person | Convergence for other people | - |
| `PROFILE_TTL_MS` 7 days | Age after which a profile is refused as expired | Cross-day drift of that person on each device at 1, 2 and 8 days; day 8 tests the current value directly (the replay comparison's `EXPIRED_SESSION_DELAY_MS`) | The TTL itself: one person's drift is an indication for the expiry, not a population bound. Provisional with margin and label | - |
| `MEANINGFUL_IMPROVEMENT` 0.02 | Smallest mean paired MAE reduction of a calibrated arm (VARIED cohort), coefficient units | Run-to-run spread of the uncalibrated estimator for that person (lower bound via the 2 x trial-to-trial rule) | Whether 0.02 clears that lower bound | The error side: needs a per-frame intensity reference (for example v2's annotated `cheek_puff_intensity`) |
| `NON_INFERIORITY_MARGIN` 0.01 | Largest MAE increase tolerated for any person, cohort or stratum, coefficient units | Whether 0.01 is at least that person's trial-to-trial SD of an unchanged baseline (if not, a no-op arm fails by noise) | Same as above | The error side: needs the reference |
| `BOOTSTRAP_RESAMPLES` 2 000, `CONFIDENCE` 0.95 | Interval method of the replay comparison | Nothing (methodological) | - | `OWNER DECISION`: v2 uses 10 000 replicates |
| `LATER_SESSION_DELAY_MS` 1 day, `EXPIRED_SESSION_DELAY_MS` 8 days | Synthetic replay delays | The actual recorded delays of the day-2 and day-8 sessions | - | - |

What stays a human decision: what to do for a person whose genuine rest exceeds a fixed ceiling on a
channel (refusing that channel is the current behaviour); whether a TTL is per device or per person;
whether improvement in the VARIED cohort alone is enough; the size of every safety margin.

## 6. Capture-gate defaults introduced here (owner confirmation needed)

All are opt-in through the calibration protocol only; every other protocol keeps `HardGate` alone and
publishes as before. With one person, "replace from the pilot" means a device-specific value labelled
with the recorded people and devices.

| Default | Value | Basis | How to replace |
|---|---|---|---|
| Start-gate yaw and pitch (`CaptureFramingPolicy.CALIBRATION_V1`) | abs(sine) <= 0.26 (about 15 degrees) | Stricter than `HeadPose.isFrontal` (0.42) so a take starts frontal | Start-gate pose on accepted takes vs frontal fraction inside the take |
| Start-gate face-box Laplacian variance | >= 20 (squared 8-bit luma) | Not derived; Android only, iOS records `sharpnessObserved: false` | Sidecar records the raw value at every Android start; set from the pilot distribution and from takes later judged blurred |
| Minimum measured fps | 20 | Throttling below the usual about 30 fps | Lowest per-session fps of accepted sessions per device |
| Longest frame gap and longest face loss | 200 ms | v2 `stale_after_ms` | Tied to v2; change together |
| Face-present fraction | 0.95 | Not derived | Lowest accepted-session value per device, indicative |
| Frontal fraction inside scored spans | 0.90 at abs(sine) <= 0.42 | `HeadPose` default 25 degrees; head-turn takes exempt | Lowest accepted-session value per device, indicative |
| Retakes per slot before a session is invalid | 3 | Operator rule, not derived | Owner decision |

Face loss is used as a **proxy** for occlusion (`face_lost_occlusion_proxy`): Face Landmarker and
ARKit give no occlusion signal, so a hand over the face that does not lose tracking is not detected.

Known limitation: a take sent back for retake is discarded before anything is written, so the pilot
sees only accepted takes and the count of retakes the operator noted. Calibrating the retake bar from
rejected takes needs a separate, reviewed change that keeps rejected-take quality reports.

## 7. Replay export

`ObservationReplayExport` turns a take's records into a BASELINE `facelink-observation-replay/1`
input, the format #1043's observation lane reads. The contract on master admits synthetic input only
(`synthetic: true`, `COEFFICIENT_ONLY_SYNTHETIC`), so the exporter refuses real takes. Follow-up:
the contract needs an authorized non-synthetic input kind before recorded calibration takes can be
replayed; the #1043 lane should then be cross-checked against `tools/facelink_conformance/tests/test_calibration_take_export.py`.

## 8. Operator runbook

`NOT_RUN`. Physical participant work needs separate owner authorization (v2
`physical_participant_work_requires_separate_owner_authorization`); this document does not grant it.

Before the first session, write a session log with one row per planned session: person (a local
pseudonym, never a name in any file that leaves the machine), device model, day index, session index,
date and time, lighting, eyewear.

### 8.1 Common steps

1. Install a clean build whose source commit is recorded in `take.json` provenance. Use the same build
   for all sessions of one device; a build change starts a new pilot for that device. Keep the device
   on mains power, screen brightness fixed, at arm's length on a stand at eye height, with even
   frontal light.
2. Decide the day index (1-based day of the schedule: 1, 1, 2, 8) and the session index (1-based within
   that day: 1, 2, 1, 1), and open the calibration route with them (8.2 or 8.3). Each day/session
   records into its own root, `capture-calibration-d<day>-s<session>`; reopening the same indices
   resumes that session, and no other protocol's run is touched.
3. Confirm the introduction says 11 takes; any other count means the wrong route, so stop.
4. For each take, the screen shows one line naming only the first unmet condition (face in frame,
   centred, distance, size, light, face the camera, hold still for focus). Recording starts
   automatically three seconds after every condition holds. Follow the on-screen cue; do not push
   expression intensity beyond the cue, and keep it similar across sessions.
5. If the screen reports that the take conditions broke (`quality_retake`), the take was discarded;
   press retry for the same slot and note the retake in the session log. A slot that needs more than
   three retakes ends the session as invalid.
6. Pause between takes when needed; the slot order is fixed.
7. After slot 11, copy the session root to the authorized local machine (8.2 or 8.3). Keep it there
   only; never commit it or upload it to hosted CI.

### 8.2 Android (`captureApp`)

```bash
adb shell am start -S \
  -n io.github.kmpfacelink.capture.app/.CaptureActivity \
  --es study_protocol threshold_calibration_coefficient_11_v1 \
  --ei calibration_day 1 --ei calibration_session 1
```

A launch without both indices stops before the camera opens. The root is
`files/capture-calibration-d<day>-s<session>`. To copy a session:

```bash
adb exec-out run-as io.github.kmpfacelink.capture.app \
  tar c -C files/capture-calibration-d1-s1 takes > calibration-d1-s1.tar
```

### 8.3 iOS (`captureIosApp`)

Add `--threshold-calibration` to the scheme's launch arguments and run the app. Before the camera
opens, a form asks for the day (`日`) and the session within that day (`その日のセッション`); `撮影を開始`
stays disabled until both are whole numbers of at least 1. The root is
`Documents/capture-calibration-d<day>-s<session>` in the app container; copy it with the app container
download of Xcode's device window on the authorized machine. iOS does not observe sharpness and records
`sharpnessObserved: false`. Not compiled or run locally: CI builds the app for the simulator in
`sdkQualityCheck` (`buildCaptureIosSimulator`); no device run has been made.

### 8.4 Valid session

A **valid session** is one where:

- all 11 slots have a published take in the same study run, recorded in one sitting on one device with
  one build;
- every take has a `take-condition.json` whose `takeManifestSha256` equals the SHA-256 of its
  `take.json`, whose `protocolId` is `THRESHOLD_CALIBRATION_COEFFICIENT_11_V1`, and whose quality
  verdict is `ACCEPT`;
- the day and session indices in the sidecar match the session log;
- no slot exceeded three retakes and the operator logged no protocol deviation (left the frame for
  long, talked during holds, changed glasses or lighting mid-session).

A **complete pilot** for one person and device is the four valid sessions d1-s1, d1-s2, d2-s1 and
d8-s1. A missed day is recorded as missing, not replaced by a different delay under the same index.
