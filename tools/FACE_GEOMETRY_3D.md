# Offline 3D face geometry

`face_geometry_3d.py` estimates neutral shape and expression from the 66-point OpenSeeFace layout. It uses Python and NumPy. The tool provides offline research code with caller-provided RGB-derived landmark observations. It ships without trained weights or image assets.

Each observation has `landmarks` as a finite 66 × 2 array of pixels in full-frame coordinates from the upper-left origin, and `confidence` as 66 finite nonnegative values. Monocular input also needs positive `width` and `height`. Supply `{"landmarks": None}` for a missing detection. Invalid numeric input raises `ValueError`. Inference returns a four-item tuple. For an unavailable or rejected estimate its coefficient field is `None` and its reason field explains the rejection.

`triangulate` uses finite 3 × 4 perspective matrices mapping a shared 3D coordinate system to the same image pixel convention. Supply observations of the same face and expression from at least three distinct camera centers. Every point needs two nonparallel rays with positive confidence from distinct centers. The diagnostic is the median pixel residual from the initial triangulation, before robust reweighting.

```python
from tools.face_geometry_3d import infer, learn, neutral_codes, triangulate

# views_for_one_pose contains (projection_matrix, observation) pairs.
points, initial_residual_px = triangulate(views_for_one_pose)

# development_captures contains (identity, expression_command, triangulated_points) triples.
# Commands are (jaw, left blink, right blink, smile) in [0, 1].
# Use at least three identities with neutral captures and independent expression commands.
model = learn(development_captures, frontal_development_projection)
identity = neutral_codes(model, earlier_neutral_frames)
coefficients, reason, pose_ms, joint_fit_ms = infer(model, current_frame, identity)
```

The monocular solve estimates camera pose from the input landmarks and assumes the focal length is 1.3 times the image width. Its confidence and reprojection gate is intended for experimental comparisons. It does not establish camera accuracy, expression visibility, or device performance.

Run the generated-coordinate tests from the repository root with NumPy available.

```sh
python3 tools/test_face_geometry_3d.py -q
```
