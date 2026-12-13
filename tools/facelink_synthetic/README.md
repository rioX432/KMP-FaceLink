# Synthetic RGB-D sequence fixtures (`facelink-synthetic-rgbd-sequence/1`)

This package defines a versioned fixture format for scripted synthetic RGB-D sequences with
geometric reference labels, a validator for it, and a generator with one working backend. It
extends the existing synthetic numeric fixtures (the replay inputs of #1020 and the evaluation
dataset of #1023); it does not replace them.

**Claim boundary.** Synthetic truth is valid for the simulated geometry only. A fixture is not
evidence of accuracy on real people, of TrueDepth or any other depth sensor, or of ARKit coefficient
values. Every manifest carries `claim_boundary: simulated_geometry_only_not_human_sensor_or_arkit_accuracy`.

## Status

| Part | Status |
|---|---|
| Fixture schema, manifest and hash binding | Implemented (`sequence_contract.py`) |
| Validator and mutation controls | Implemented (`validate_sequence.py`, `tests/`) |
| Generator interface: recipe + one command | Implemented (`generate.py`, `recipe.py`) |
| `procedural-numeric/1` backend (spheres and cards, no face) | Implemented, runs in CI |
| `blender-rig/1` photoreal rig backend | **BLOCKED**: asset and derivative rights for human-like rigs await an owner decision; no Blender, `bpy` or face asset is installed or vendored. The stub refuses to run and never reports success. |
| Reviewable images/video of face expressions | **NOT_RUN**: needs the rig backend |
| Real FaceLink estimator on rendered frames, QA-01 comparator, detector failure denominators | **NOT_RUN**: needs rendered faces |
| Noise, blur, exposure and compression options | In the schema; the procedural backend refuses non-zero values (`unsupported`), and the validator accepts only noise-free depth |
| Eye/gaze pose labels | Not in schema 1; head pose only |

## One command

From the repository root (Python 3.10+, standard library only):

```sh
python3 -m tools.facelink_synthetic.generate \
    --recipe tools/facelink_synthetic/recipes/procedural-smoke-v1.json \
    --output build/synthetic-fixtures/procedural-smoke-v1 \
    --expect-manifest tools/facelink_synthetic/fixtures/procedural-smoke-v1.manifest.json
```

It validates the recipe, enforces the storage bound, renders in memory, writes to a temporary
sibling folder, runs the full validator, compares the manifest byte for byte with the committed
one, and only then renames the folder into place. Exit codes: 0 PASS, 1 FAIL, 2 invalid or
unsupported recipe, 3 BLOCKED. An existing output folder is never overwritten.

To validate a fixture folder on its own:

```sh
python3 -m tools.facelink_synthetic.validate_sequence <fixture-dir> [--recipe <recipe.json>]
```

Tests: `python3 -m unittest tools.facelink_synthetic.tests.test_synthetic_sequence` (CI: the
"Replay conformance tooling tests" step).

## Fixture layout

| File | Content |
|---|---|
| `manifest.json` | Everything below plus SHA-256 and size of every payload |
| `rgb.rgba` | RGBA_8888 frames, row-major, top-left origin, no padding (the `RawFrame` pixel layout) |
| `depth.u16le` | Depth registered to RGB, little-endian uint16, Z along the optical axis in `depth_unit_m`; 0 means no valid sample |
| `segmentation.u8` | Class per pixel: 0 background, 1 subject, 2 occluder |
| `labels.jsonl` | Measured simulated geometry per frame |
| `rig_controls.jsonl` | Rig control values per frame (`rig.*`), metadata only |

Manifest sections: `generator` (backend, renderer name/version/binary hash, generator source hash,
whether bit-identical reruns are expected), `assets` and `rights` (asset hashes, licence and
approval references, human likeness, identifiable person, derivation, generative alteration),
`identity` (identity, scene, seed, development/holdout split), `timeline` (rational FPS, start time,
phase codes and contiguous phases starting with `PRE_ROLL`), `coordinate_system`, `camera`
(render size, pinhole intrinsics, no distortion), `image` (crop, mirror), `depth`, `segmentation`,
`extrinsics` (`world_from_camera`, `rgb_from_depth`), `degradations`, `payloads`, `labels`,
`rig_controls`, `reference_events`, `reconstruction`.

Phase codes are the `CapturePhase` codes of `kmp-facelink-capture` (PRE_ROLL 1, NEUTRAL 2, ACTED 3).
Frame time is exact integer arithmetic: `start + floor(index * 1e9 * fps_den / fps_num)` ns, and the
inference timestamp is that value in whole milliseconds, matching `RawFrame`'s two timestamps.

### Labels versus rig controls

`labels.jsonl` holds what the geometry shows: named 3D points in the camera frame (metres), their
projection into the stored image, `visible` / `occluded` / `out_of_frame`, the head pose (unit
quaternion and translation) and distance measures such as eyelid and lip aperture. Rig control
values live only in `rig_controls.jsonl` and are declared
`rig_control_metadata_not_arkit_ground_truth`. No label, measure, event or rig control may be named
after an ARKit channel, and schema 1 rejects mouth-interior points (teeth, tongue): there is no
geometry for them, so no label may be invented.

Reference event intervals (`eye_closure_left/right`, `mouth_open`) are derived from the measured
distances and visibility with the shared extractor of `tools/facelink_conformance/event_metrics.py`,
not from the rig controls. Pre-roll frames are not scored; frames where a measure's points are not
visible are unobservable and censor an event in progress.

### Conventions

- Camera frame: +X right, +Y down, +Z forward. Head frame: +X toward the subject's left, +Y down,
  +Z into the head, so an unrotated head facing the camera has the camera's axes.
- Pixel (i, j) covers [i, i+1) x [j, j+1). Intrinsics describe the render; the stored image is the
  crop, then optionally mirrored left-right.

## Validator checks

Each failure names its check. Thresholds are constants in `validate_sequence.py`:

| Check | Rule |
|---|---|
| `schema`, `axes`, `units`, `rights`, `separation` | Strict structure (unknown/missing keys, duplicate keys and non-finite numbers rejected); only the declared axis and metre conventions; rights consistent with the asset kind |
| `hash` | Payload size and SHA-256; optional recipe digest binding |
| `time` | Indices, exact timestamps from FPS, phase codes, payload sizes equal to `frame_count` frames |
| `extrinsics` | `rgb_from_depth` is the identity; `world_from_camera` is rigid (tolerance 1e-9) |
| `units` | Points and head translation within 0.1 to 3.0 m of the camera |
| `projection` | Stored 2D point equals the projection of the 3D point within 1e-3 px |
| `side` | Left/right points at least 2 mm on the correct side of the head frame |
| `visibility`, `depth_registration` | Visible: Z within the 2x2 neighbourhood depth range ± (half a depth step + 1 mm); at most 10% of visible samples may be unverifiable (silhouette edge or dropout). Occluded: a depth sample at least 1 cm in front. Out-of-frame: the projection is outside the image |
| `measures` | Stored distances equal point distances within 1e-6 m |
| `rigidity` | Rigid points keep head-frame coordinates within 1e-5 m |
| `events` | Stored intervals and censored counts equal the re-derived ones |

The tests mutate a generated fixture and re-bind its hash, so the semantic check must catch each of:
left/right point, measure and event swaps; mirror flag flip; wrong depth unit; millimetres written
as metres; changed FPS and shifted timestamps; shifted events; reopened eyelid geometry; occluded
point labelled visible and the reverse; a point pushed off the surface; a wrong head pose; ARKit
names; mouth-interior labels; and edited bytes without re-binding (hash).

## Backends

`procedural-numeric/1` renders a sphere "head" with named surface points, a flat backdrop and an
optional moving occluder card. Four rig controls drive two lid closures, jaw opening and head yaw.
Grazing-incidence subject pixels drop out of the depth map. It uses only IEEE-754 arithmetic and
`math.sqrt`, so reruns are bit-identical across platforms. Its recipe also lists the motion it
requests (`expected_events`); generation fails if the measured geometry does not show exactly those
events.

`blender-rig/1` is a stub. It requires `recipe.asset_manifest` to point to a
`facelink-synthetic-asset-manifest/1` file whose every asset has a source, SHA-256, licence
identifier, licence verifier, rights approval reference, `identifiable_person: false` and
`approved_for_product_qa: true`. It checks this without opening any asset file, then refuses
because no renderer exists here. No licence of MPFB2, FLAME, Microsoft FaceSynthetics or any other
asset has been assessed in this repository; that is the owner decision the backend waits for. A
real backend must emit this same fixture format, record the Blender binary hash and every asset hash,
set `bit_identical_rerender: false` unless proven, and pass the same validator.

## Reconstruction, storage, cleanup and retention

- Only recipes and manifests are committed. Payloads are regenerated on demand; the committed
  manifest pins their exact hashes, so a regenerated fixture is checked byte for byte.
- After changing a recipe or any file in `procedural_backend.SOURCE_FILES`, regenerate and copy the
  new `manifest.json` over the committed one; the test fails until you do.
- Generate into `build/synthetic-fixtures/` (ignored by Git). Delete a fixture folder when done; the
  generator never overwrites one and removes its temporary folder on any failure.
- Every recipe has `storage.max_total_bytes`, checked before rendering and after; the generator's
  hard ceiling is 256 MiB per fixture. The CI smoke fixture is about 1.1 MB and never leaves the
  runner.
- A format or content change gets a new `fixture_id` suffix (`-v2`, ...). Keep committed manifests of
  versions still referenced by tests; delete local payload folders of superseded versions.
- Never commit rendered payloads, images or video, and never store frames after generative
  alteration with the original labels.
