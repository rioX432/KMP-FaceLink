"""Pinhole camera, rigid-transform and image-crop arithmetic shared by the generator and the validator.

Only IEEE-754 arithmetic and `math.sqrt` (correctly rounded on every conforming platform) are used,
so the procedural backend produces the same bytes on Linux and macOS. No trigonometric function is
called: rotations are carried as unit quaternions.

Conventions (schema `facelink-synthetic-rgbd-sequence/1`):

* Camera frame: +X right, +Y down, +Z forward (into the scene), metres. The RGB camera is the
  reference camera; depth is registered to it.
* Pixel coordinates: origin at the top-left corner of the top-left pixel, so pixel (i, j) covers
  [i, i + 1) x [j, j + 1) and its centre is (i + 0.5, j + 0.5).
* The image is rendered at the declared render size, cropped to the declared rectangle, then
  optionally mirrored left-right. Intrinsics always describe the render size.
"""

from __future__ import annotations

from dataclasses import dataclass
from math import sqrt
from typing import Sequence

Vector = tuple[float, float, float]
Matrix = tuple[Vector, Vector, Vector]


@dataclass(frozen=True)
class Intrinsics:
    fx: float
    fy: float
    cx: float
    cy: float


@dataclass(frozen=True)
class ImageWindow:
    """The stored image: a crop of the render, optionally mirrored left-right."""

    crop_x: int
    crop_y: int
    width: int
    height: int
    mirrored: bool


def dot(a: Sequence[float], b: Sequence[float]) -> float:
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]


def sub(a: Sequence[float], b: Sequence[float]) -> Vector:
    return (a[0] - b[0], a[1] - b[1], a[2] - b[2])


def add(a: Sequence[float], b: Sequence[float]) -> Vector:
    return (a[0] + b[0], a[1] + b[1], a[2] + b[2])


def scale(a: Sequence[float], factor: float) -> Vector:
    return (a[0] * factor, a[1] * factor, a[2] * factor)


def norm(a: Sequence[float]) -> float:
    return sqrt(dot(a, a))


def distance(a: Sequence[float], b: Sequence[float]) -> float:
    return norm(sub(a, b))


def normalize_quaternion(q: Sequence[float]) -> tuple[float, float, float, float]:
    length = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    if length == 0.0:
        raise ValueError("a rotation quaternion must be non-zero")
    return (q[0] / length, q[1] / length, q[2] / length, q[3] / length)


def quaternion_matrix(q: Sequence[float]) -> Matrix:
    """Rotation matrix of a (w, x, y, z) quaternion, normalised first."""
    w, x, y, z = normalize_quaternion(q)
    return (
        (1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y)),
        (2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x)),
        (2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)),
    )


def rotate(matrix: Matrix, v: Sequence[float]) -> Vector:
    return (dot(matrix[0], v), dot(matrix[1], v), dot(matrix[2], v))


def rotate_transposed(matrix: Matrix, v: Sequence[float]) -> Vector:
    return (
        matrix[0][0] * v[0] + matrix[1][0] * v[1] + matrix[2][0] * v[2],
        matrix[0][1] * v[0] + matrix[1][1] * v[1] + matrix[2][1] * v[2],
        matrix[0][2] * v[0] + matrix[1][2] * v[1] + matrix[2][2] * v[2],
    )


def head_to_camera(rotation_wxyz: Sequence[float], translation_m: Sequence[float], p: Sequence[float]) -> Vector:
    return add(rotate(quaternion_matrix(rotation_wxyz), p), translation_m)


def camera_to_head(rotation_wxyz: Sequence[float], translation_m: Sequence[float], p: Sequence[float]) -> Vector:
    return rotate_transposed(quaternion_matrix(rotation_wxyz), sub(p, translation_m))


def project_render(intrinsics: Intrinsics, p: Sequence[float]) -> tuple[float, float]:
    """Render-image pixel coordinates of a camera-frame point with positive depth."""
    if not p[2] > 0.0:
        raise ValueError("a point must be in front of the camera to be projected")
    return (intrinsics.fx * p[0] / p[2] + intrinsics.cx, intrinsics.fy * p[1] / p[2] + intrinsics.cy)


def render_to_stored(window: ImageWindow, u: float, v: float) -> tuple[float, float]:
    stored_u = u - window.crop_x
    stored_v = v - window.crop_y
    if window.mirrored:
        stored_u = window.width - stored_u
    return (stored_u, stored_v)


def stored_to_render(window: ImageWindow, u: float, v: float) -> tuple[float, float]:
    render_u = window.width - u if window.mirrored else u
    return (render_u + window.crop_x, v + window.crop_y)


def project_stored(intrinsics: Intrinsics, window: ImageWindow, p: Sequence[float]) -> tuple[float, float]:
    u, v = project_render(intrinsics, p)
    return render_to_stored(window, u, v)


def inside(window: ImageWindow, u: float, v: float) -> bool:
    return 0.0 <= u < window.width and 0.0 <= v < window.height


def pixel_ray(intrinsics: Intrinsics, window: ImageWindow, column: int, row: int) -> Vector:
    """Camera-frame ray (z component 1) through the centre of a stored pixel."""
    u, v = stored_to_render(window, column + 0.5, row + 0.5)
    return ((u - intrinsics.cx) / intrinsics.fx, (v - intrinsics.cy) / intrinsics.fy, 1.0)


def is_rigid_matrix(rows: Sequence[Sequence[float]], tolerance: float) -> bool:
    """True for a 4x4 row-major homogeneous transform with an orthonormal, right-handed rotation."""
    if len(rows) != 4 or any(len(row) != 4 for row in rows):
        return False
    if any(abs(value - expected) > tolerance for value, expected in zip(rows[3], (0.0, 0.0, 0.0, 1.0))):
        return False
    rotation = [row[:3] for row in rows[:3]]
    for i in range(3):
        for j in range(3):
            expected = 1.0 if i == j else 0.0
            if abs(dot(rotation[i], rotation[j]) - expected) > tolerance:
                return False
    a, b, c = rotation
    determinant = (
        a[0] * (b[1] * c[2] - b[2] * c[1]) - a[1] * (b[0] * c[2] - b[2] * c[0]) + a[2] * (b[0] * c[1] - b[1] * c[0])
    )
    return abs(determinant - 1.0) <= tolerance


IDENTITY_4X4: tuple[tuple[float, ...], ...] = (
    (1.0, 0.0, 0.0, 0.0),
    (0.0, 1.0, 0.0, 0.0),
    (0.0, 0.0, 1.0, 0.0),
    (0.0, 0.0, 0.0, 1.0),
)
