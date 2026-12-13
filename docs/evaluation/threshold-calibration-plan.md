# Threshold calibration plan

Status: **draft, nothing run.** No person has been recorded with this plan. Every item that needs a
device, a participant, a reference measurement or an owner decision is marked `NOT_RUN` or
`OWNER DECISION`. The values below are the provisional ones in the open pull requests; this document
says what data would replace them and how, not what they should become.

It covers:

- the provisional evaluation thresholds of #1045 (`tools/facelink_evaluation/protocols/face-quality-protocol-v2.json`
  on `claude/facelink-evalx-1213`);
- the provisional personal-profile thresholds of #1046 (`PersonalProfileFitter`,
  `PersonalProfileLifecycle` and `PersonalReplayComparison` on `claude/facelink-profile-1213`);
- the new capture-gate defaults this plan's own recording protocol introduces;
- the operator runbook for that recording protocol.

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

What this gives:

- estimator coefficient noise and repeatability, per channel, per person, per device, per day;
- tracking availability and timing (fps, gaps, face loss) under a written quality bar;
- cross-day drift of the same person on the same device.

What it cannot give on its own:

- **any millimetre or degree truth.** #1045's continuous signals are `truth_source:
  calibrated_geometry` (eye and lip aperture in mm, head yaw in degrees) or
  `independent_human_annotation` (cheek-puff intensity). ARKit is a comparator only
  (`arkit_is_ground_truth: false`). A coefficient is not an aperture, and `unit_conversion` is
  `refused` in v2. So every #1045 threshold in millimetres is `BLOCKED` on a reference source that is
  out of scope here (calibrated RGB-D such as #1036, or the #1045 annotation handbook process);
- the error of an estimator against truth, which #1046's MAE thresholds are defined on.

The calibration recording therefore supplies the **noise side** of each derivation (how much an
unchanged system moves between repetitions), and the reference measurement, where one is needed,
supplies the **error side**.

## 2. Derivation methods used below

Defined once, referred to by name:

- **Noise floor (P95):** for one channel and one person, the SD of the coefficient over the steady
  part of a `NEUTRAL` span (the span after the pre-roll; frames from the post-take check's scored
  window only). The noise floor is the 95th percentile of that SD across participants.
- **Trial-to-trial SD:** for one expression and one person, the SD of the four hold means (two takes
  x two holds). Pooled across participants as the root mean square.
- **2 x trial-to-trial rule:** a meaningful improvement must be at least twice the pooled
  trial-to-trial SD of the quantity being compared, so that a no-op change cannot pass by repetition
  noise alone; a non-inferiority margin must be at least the pooled trial-to-trial SD, so that a no-op
  change does not fail by repetition noise alone. Where the provisional value violates either side,
  the provisional value is reported as unsupported, not silently changed.
- **Sample-size convergence:** recompute the derived value on the first n participants for
  n = 4, 5, ..., N with a participant-cluster bootstrap (v2 statistics: 10 000 replicates, seed
  20261211, 95 % percentile). The value has converged when the CI half-width stops shrinking by more
  than 10 % per added participant and lies within the decision resolution of the threshold. v2 requires
  at least 12 independent participants (`minimum_independent_participants`) for any score; the pilot
  that sets thresholds must use participants disjoint from the evaluation split (v2 `splits`).
- **Cross-day drift:** for one person, the difference between the day-d and day-1 per-channel neutral
  baseline (upper median of the steady neutral span), d in {1 (second session same day), 2, 4, 8}.

## 3. #1045 evaluation thresholds (protocol v2 draft)

| Threshold | Meaning and unit | Data | Derivation | Status |
|---|---|---|---|---|
| `eye_aperture_*` MAE `meaningful_improvement` 0.3 | Mean absolute error reduction of palpebral aperture vs calibrated reference, mm | Calibrated eye-aperture reference synchronized with the estimator on `neutral`, `blink`, `head_turn` tasks; this recording gives the repeatability of the estimator side | 2 x trial-to-trial rule on the paired per-participant MAE difference, then sample-size convergence | `BLOCKED` (no mm reference), `NOT_RUN` |
| `eye_aperture_*` MAE `non_inferiority_margin` 0.2 | Largest tolerated MAE increase, mm | Same | Lower side of the 2 x trial-to-trial rule; must also be resolvable against the reference's own repeatability (v2 `max_reference_uncertainty` 0.5 mm per sample), or the margin is not measurable | `BLOCKED`, `NOT_RUN` |
| `eye_aperture_*` `coverage` margin 0.02 and floor 0.9 | Fraction of reference-eligible time with a usable estimate | This recording: face-present fraction and longest gap per take (sidecar), split by device | Margin: P95 of the session-to-session difference in coverage of an unchanged build; floor: lower 5 % of per-participant coverage on accepted sessions, compared with 0.9 | `NOT_RUN` |
| `eye_aperture_*` `peak_amplitude_error` margin 0.05 | Relative error of blink peak amplitude, fraction | Blink takes plus reference; this recording gives repeat-blink amplitude spread in coefficient units only | 2 x trial-to-trial rule on the relative amplitude error | `BLOCKED` (reference), `NOT_RUN` |
| `lip_aperture` MAE margin 0.5 | MAE increase of inner-lip aperture, mm | Jaw-open holds plus reference | As for eye aperture | `BLOCKED`, `NOT_RUN` |
| `continuous_scoring.stale_after_ms` 200, `max_hold_ms` 50 | Age at which an estimate is unusable; zero-order-hold limit | Sidecar frame-interval distribution and longest gaps per device | `stale_after_ms` must exceed the P99 frame interval on every supported device profile; `max_hold_ms` should cover the median interval (about 33 ms at 30 fps) | `NOT_RUN` |
| `minimum_independent_participants` 12 | Smallest participant count for a score | Pilot | Sample-size convergence of each derived threshold above | `OWNER DECISION` after pilot |

What stays a human decision: whether a mm improvement of a given size matters to users at all (the
meaningful improvement is a product judgement, bounded below by noise, not derived from it); which
device profiles are in scope; whether a stratum with too few participants blocks the decision
(`require_all_strata_sufficient`).

## 4. #1046 personal-profile thresholds

| Threshold | Meaning and unit | Data | Derivation | Status |
|---|---|---|---|---|
| `NEUTRAL_BASELINE_CEILING` 0.5 | Highest upper-median neutral baseline of an estimator coefficient accepted as rest; a channel at or above it is refused as a held expression. Coefficient units (0..1) | Slots 1, 6, 11 (genuine neutral) and the hold spans of slots 2-4, 7-9 (held expressions), all participants and sessions | Distribution per channel: genuine neutral baselines vs held-expression baselines. Report the P99.5 of genuine neutral and the P5 of held expression; a ceiling between them refuses held expressions without refusing real rest. If the two overlap for a channel, report the overlap instead of a ceiling | `NOT_RUN` |
| `MAX_ENROLLMENT_SAMPLES` 3 000 | Bound on enrollment samples across all takes (90 s at up to 33 fps) | Sidecar measured fps per device; convergence of fitted channel ranges vs samples used | Bound = P99 measured fps across supported devices x longest enrollment duration; check that fitting on the first k samples changes each fitted range by less than `NON_INFERIORITY_MARGIN` (0.01) well before the bound | `NOT_RUN` |
| `PROFILE_TTL_MS` 7 days | Age after which a profile is refused as expired | Repeated sessions on days 1, 2, 4, 8 with the same person and device | Cross-day drift: the TTL is the largest tested delay at which the drift of every kept channel stays within `NON_INFERIORITY_MARGIN` for at least 95 % of participants. Day 8 tests the current value directly (the replay comparison's `EXPIRED_SESSION_DELAY_MS`) | `NOT_RUN` |
| `MEANINGFUL_IMPROVEMENT` 0.02 | Smallest mean paired MAE reduction of a calibrated arm (VARIED cohort), coefficient units | Needs an intensity reference per frame (for example v2's annotated `cheek_puff_intensity`); this recording gives the run-to-run spread of the uncalibrated estimator | 2 x trial-to-trial rule on the paired MAE difference between two baseline runs of the same takes | `BLOCKED` (reference), `NOT_RUN` |
| `NON_INFERIORITY_MARGIN` 0.01 | Largest MAE increase tolerated for any person, cohort or stratum, coefficient units | Same | Must be at least the pooled trial-to-trial SD of the per-person MAE of an unchanged baseline, or a no-op arm fails by noise | `BLOCKED` (reference), `NOT_RUN` |
| `BOOTSTRAP_RESAMPLES` 2 000, `CONFIDENCE` 0.95 | Interval method of the replay comparison | None | Methodological; v2 uses 10 000 replicates, which the owner may want to align | `OWNER DECISION` |
| `LATER_SESSION_DELAY_MS` 1 day, `EXPIRED_SESSION_DELAY_MS` 8 days | Synthetic replay delays | Schedule below records day 2 and day 8 | Replace the synthetic delays by the recorded ones | `NOT_RUN` |

What stays a human decision: what to do for a person whose genuine rest exceeds the ceiling on a
channel (refusing that channel is the current behaviour); whether a TTL is per device or per person;
whether improvement in the VARIED cohort alone is enough.

## 5. Capture-gate defaults introduced here (owner confirmation needed)

All are opt-in through the calibration protocol only; every other protocol keeps `HardGate` alone and
publishes as before.

| Default | Value | Basis | How to replace |
|---|---|---|---|
| Start-gate yaw and pitch (`CaptureFramingPolicy.CALIBRATION_V1`) | abs(sine) <= 0.26 (about 15 degrees) | Stricter than `HeadPose.isFrontal` (0.42) so a take starts frontal | Distribution of start-gate pose on accepted takes vs frontal fraction inside the take |
| Start-gate face-box Laplacian variance | >= 20 (squared 8-bit luma) | Not derived; Android only, iOS records `sharpnessObserved: false` | Sidecar records the raw value at every Android start; set from the pilot distribution and from takes later judged blurred |
| Minimum measured fps | 20 | Throttling below the usual about 30 fps | P1 of accepted sessions per device |
| Longest frame gap and longest face loss | 200 ms | v2 `stale_after_ms` | Tied to v2; change together |
| Face-present fraction | 0.95 | Not derived | P5 of accepted sessions |
| Frontal fraction inside scored spans | 0.90 at abs(sine) <= 0.42 | `HeadPose` default 25 degrees; head-turn takes exempt | P5 of accepted sessions |

Face loss is used as a **proxy** for occlusion (`face_lost_occlusion_proxy`): Face Landmarker and
ARKit give no occlusion signal, so a hand over the face that does not lose tracking is not detected.

Known limitation: a take sent back for retake is discarded before anything is written, so the pilot
sees only accepted takes and the count of retakes the operator noted. Calibrating the retake bar from
rejected takes needs a separate, reviewed change that keeps rejected-take quality reports.

## 6. Replay export

`ObservationReplayExport` turns a take's records into a BASELINE `facelink-observation-replay/1`
input, the format #1043's observation lane reads. The contract on master admits synthetic input only
(`synthetic: true`, `COEFFICIENT_ONLY_SYNTHETIC`), so the exporter refuses real takes. Follow-up:
the contract needs an authorized non-synthetic input kind before recorded calibration takes can be
replayed; the #1043 lane should then be cross-checked against `tools/facelink_conformance/tests/test_calibration_take_export.py`.

## 7. Recording schedule

`OWNER DECISION`, proposed:

- Pilot participants disjoint from any evaluation split, at least 12 (v2 minimum), more if
  sample-size convergence has not been reached.
- Per participant and device: day 1 session 1 and session 2 (same-day repeat, at least 30 min apart),
  day 2, day 4, day 8. Five sessions, about 5 minutes of takes each.
- At least two device profiles if device is a stratum of the decision.
- Lighting and eyewear recorded as v2 condition keys by the operator, outside the take files.

## 8. Operator runbook (Android)

`NOT_RUN`. Physical participant work needs separate owner authorization (v2
`physical_participant_work_requires_separate_owner_authorization`); this document does not grant it.

1. Install a clean build of `captureApp` whose source commit is recorded in `take.json` provenance.
   Keep the device on mains power, screen brightness fixed, at arm's length on a stand at eye height,
   with even frontal light.
2. Decide the day index (1-based day of the participant's schedule) and the session index (1-based
   within that day). Launch:

   ```bash
   adb shell am start -S \
     -n io.github.kmpfacelink.capture.app/.CaptureActivity \
     --es study_protocol threshold_calibration_coefficient_11_v1 \
     --ei calibration_day 1 --ei calibration_session 1
   ```

   A launch without both indices stops before the camera opens. Each day/session records into its own
   root, `files/capture-calibration-d<day>-s<session>`; relaunching the same indices resumes that
   session, and no other protocol's run is touched.
3. Confirm the introduction says 11 takes. Read it to the participant.
4. For each take, the screen shows one line naming only the first unmet condition (face in frame,
   centred, distance, size, light, face the camera, hold still for focus). Recording starts
   automatically three seconds after every condition holds. Follow the on-screen cue; do not coach
   expression intensity beyond the cue.
5. If the screen reports that the take conditions broke (`quality_retake`), the take was discarded;
   press retry for the same slot. Note the retake in the session log. A slot that needs more than three
   retakes ends the session as invalid.
6. Pause between takes when the participant asks; the slot order is fixed.
7. After slot 11, pull the session:

   ```bash
   adb exec-out run-as io.github.kmpfacelink.capture.app \
     tar c -C files/capture-calibration-d1-s1 takes > calibration-d1-s1.tar
   ```

   Keep it on the authorized local machine only; never commit it or upload it to hosted CI.

A **valid session** is one where:

- all 11 slots have a published take in the same study run, recorded in one sitting on one device with
  one build;
- every take has a `take-condition.json` whose `takeManifestSha256` equals the SHA-256 of its
  `take.json`, whose `protocolId` is `THRESHOLD_CALIBRATION_COEFFICIENT_11_V1`, and whose quality
  verdict is `ACCEPT`;
- the day and session indices match the schedule log;
- no slot exceeded three retakes and the operator logged no protocol deviation (participant left the
  frame for long, talked during holds, changed glasses or lighting mid-session).

iOS: `IosCaptureSessionFactory.openThresholdCalibration11` exists, but the Swift app still opens only
the registered 17-take protocol, so there is no iOS operator route yet.
