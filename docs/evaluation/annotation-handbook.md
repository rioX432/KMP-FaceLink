# Annotation handbook for independent references (#1037, draft)

This handbook defines how independent references for protocol v2 are produced, so that labels are
truth candidates rather than resemblance to a tracker. It applies only after the owner has
authorized a collection or a licensed dataset; this ticket authorizes neither.

## Independence rules

1. Annotators never see any estimator output (FaceLink, ARKit, MediaPipe or other) for the take they
   label, and do not see other annotators' labels until adjudication.
2. Labels are made from the recording itself (video, depth, calibrated rig) on the shared clock of
   the take. Estimator timestamps or values are never used to place a label.
3. ARKit and other estimators may be exported next to the labels as **reference comparators** only.
4. No emotion, intent or affect label is produced or used as truth.
5. Annotator identities are pseudonymous in any export; no participant identifier, face image or
   per-frame value enters the repository.

## Label states (per reference sample)

| State | Use when | Value and uncertainty |
|---|---|---|
| `valid` | The quantity is visible and measurable. | number and uncertainty |
| `uncertain` | Visible but annotators cannot agree within the signal's tolerance, or the annotator flags doubt. Never scored. | number and uncertainty |
| `occluded` | The region is hidden (hand, hair, glasses glare, out of frame). Never scored; starts a recovery event when it ends. | null, null |
| `invalid` | Recording defect (dropped frame, desynchronized stream, calibration failure). Never scored. | null, null |

## Continuous signals

- **Eye aperture (mm)**: distance between upper and lower eyelid margins along the line through the
  pupil centre, measured on calibrated geometry (depth or multi-view). One value per frame per eye,
  anatomical left/right (the subject's own side, not the image side).
- **Lip aperture (mm)**: inner-lip vertical distance at the midline on calibrated geometry.
- **Head yaw (degrees)**: rotation about the vertical axis relative to the camera optical axis from
  a calibrated rig or fiducials; positive to the subject's left.
- **Expression intensity (`annotated_intensity_fraction`)**: an annotator rating in [0, 1] of the
  current excursion relative to the participant's own maximal deliberate excursion recorded in an
  enrollment take of the same session series. Not a blendshape coefficient and not convertible to one.

**Uncertainty** for geometric signals is the calibration-propagated measurement uncertainty; for
annotated signals it is half the range of the independent annotators' values. Samples above the
protocol's `max_reference_uncertainty` are counted but not scored.

## Events (v1 evaluator)

Onset is the first frame of visible motion toward closure or inflation, apex the extreme frame,
offset the first frame back at rest. Event labels follow the v1 protocol task definitions and feed
the v1 event evaluator (`facelink-evaluation-report/1`); signed onset/apex/offset errors are not yet
implemented.

## Multiple annotators and disagreement

- Human-annotated signals need at least two independent annotators (`annotators_required`, enforced
  by the validator). Geometric references need at least one calibrated measurement.
- Disagreement is reported, not averaged away: the pilot records inter-annotator spread per signal
  and task, and that spread sets `max_reference_uncertainty` before freeze.
- Adjudication may change a label state to `uncertain` but may not use an estimator to break a tie.

## Export

The export is the CSV layout read by `tools/facelink_evaluation/import_pilot.py` (see its module
docstring). The importer writes the canonical digest of all imported reference traces as
`label_set_sha256` in the dataset manifest, and every report binds it. Exports stay on authorized local storage; they are never committed or uploaded to
hosted CI.
