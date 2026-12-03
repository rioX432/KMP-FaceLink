"""Learn a metric 3D landmark deformation basis and fit it by monocular reprojection."""

from dataclasses import dataclass

import numpy as np


ANCHORS = np.array([27, 28, 29, 30, 31, 33, 35, 36, 39, 42, 45])
POINTS = np.array([6, 8, 10, *range(27, 66)])
OUTER_EYES = [36, 45]
EPS = 1e-9


def triangulate(views, min_confidence=0.28):
    """Weighted multi-view DLT followed by one reprojection-based robust refit."""
    design, confidences = [], []
    for camera, observation in views:
        if observation["landmarks"] is None:
            continue
        pixels = np.array(observation["landmarks"])
        confidence = np.array(observation["confidence"])
        rows = pixels[:, :, None] * camera[2] - camera[:2]
        rows /= np.maximum(EPS, np.linalg.norm(rows[:, :, :3], axis=2, keepdims=True))
        design.append(rows)
        confidences.append(confidence)
    if len(design) < 3:
        raise ValueError("Need at least three views with detected points per expression capture")
    rows = np.stack(design, axis=1)
    weights = np.stack(confidences, axis=1)
    valid = weights >= min_confidence
    weights = np.where(valid, weights, 0.0)
    # Uncertain peripheral points remain in the output, with low confidence in inference.
    weights = np.where(valid.sum(axis=1, keepdims=True) >= 3, weights, np.stack(confidences, axis=1) * 0.2)
    weighted = rows * np.sqrt(weights[:, :, None, None])
    _, _, rhs = np.linalg.svd(weighted.reshape(66, -1, 4), full_matrices=False)
    homogeneous = rhs[:, -1, :]
    points = homogeneous[:, :3] / homogeneous[:, 3, None]
    errors = []
    for camera, observation in views:
        if observation["landmarks"] is not None:
            projected = np.c_[points, np.ones(66)] @ camera.T
            errors.append(np.linalg.norm(projected[:, :2] / projected[:, 2, None] -
                                         np.array(observation["landmarks"]), axis=1))
    errors = np.stack(errors, axis=1)
    attenuated = weights / np.maximum(1.0, errors / 4.0)
    weighted = rows * np.sqrt(attenuated[:, :, None, None])
    _, _, rhs = np.linalg.svd(weighted.reshape(66, -1, 4), full_matrices=False)
    homogeneous = rhs[:, -1, :]
    return homogeneous[:, :3] / homogeneous[:, 3, None], float(np.median(errors[valid]))


def camera_axes(projection):
    depth_axis = projection[2, :3]
    depth = depth_axis / np.linalg.norm(depth_axis)
    x, y = [row - np.dot(row, depth) * depth for row in projection[:2, :3]]
    x /= np.linalg.norm(x)
    y /= np.linalg.norm(y)
    rotation = np.stack((x, y, depth))
    if not np.allclose(rotation @ rotation.T, np.eye(3), atol=1e-5):
        raise ValueError("Projection matrix axes must form an orthonormal camera frame")
    return rotation


def align(candidate, reference):
    a, b = candidate[ANCHORS], reference[ANCHORS]
    center_a, center_b = a.mean(axis=0), b.mean(axis=0)
    u, _, vt = np.linalg.svd((a - center_a).T @ (b - center_b))
    handedness = np.diag([1, 1, np.linalg.det(u @ vt)])
    return (candidate - center_a) @ (u @ handedness @ vt) + center_b


@dataclass(frozen=True)
class Model:
    neutral: np.ndarray
    identity: np.ndarray
    expressions: np.ndarray


def learn(captures, camera):
    """Rows are (development identity, four rig values, 3D landmarks)."""
    axes = camera_axes(camera)
    neutral_frames = {}
    for identity, labels, points in captures:
        if not np.any(labels):
            rotated = points @ axes.T
            neutral_frames[identity] = (rotated[OUTER_EYES].mean(axis=0),
                                        np.linalg.norm(rotated[45] - rotated[36]))
    assert len(neutral_frames) >= 3
    refs = {}
    nominal = None
    for identity, labels, points in captures:
        if not np.any(labels):
            center, scale = neutral_frames[identity]
            ref = (points @ axes.T - center) / scale
            if nominal is None:
                nominal = ref
            refs[identity] = align(ref, nominal)
    average = np.stack(list(refs.values())).mean(axis=0)
    subject_deltas = np.stack([ref - average for ref in refs.values()]).reshape(len(refs), -1)
    _, spread, directions = np.linalg.svd(subject_deltas, full_matrices=False)
    keep = min(2, len(refs) - 1)
    identity = (directions[:keep] * (spread[:keep, None] / np.sqrt(len(refs) - 1))).reshape(keep, 66, 3)
    targets, deltas = [], []
    for name, labels, points in captures:
        if np.any(labels):
            center, scale = neutral_frames[name]
            displacement = align((points @ axes.T - center) / scale, refs[name]) - refs[name]
            targets.append(labels)
            deltas.append(displacement.reshape(-1))
    expression, _, _, _ = np.linalg.lstsq(targets, deltas, rcond=None)
    return Model(average, identity, expression.reshape(4, 66, 3))


def rotation(angles):
    sin_x, sin_y, sin_z = np.sin(angles)
    cos_x, cos_y, cos_z = np.cos(angles)
    x = np.array([[1, 0, 0], [0, cos_x, -sin_x], [0, sin_x, cos_x]])
    y = np.array([[cos_y, 0, sin_y], [0, 1, 0], [-sin_y, 0, cos_y]])
    z = np.array([[cos_z, -sin_z, 0], [sin_z, cos_z, 0], [0, 0, 1]])
    return z @ y @ x


def project(vertices, pose, intrinsics):
    f, center = intrinsics
    moved = vertices @ rotation(pose[:3]).T + np.array([*pose[3:5], np.exp(pose[5])])
    return f * moved[:, :2] / np.maximum(0.05, moved[:, 2, None]) + center


def initial_pose(points, intrinsics):
    focal, center = intrinsics
    delta = points[45] - points[36]
    scale = np.linalg.norm(delta)
    shift = points[OUTER_EYES].mean(axis=0) - center
    distance = np.clip(focal / max(8, scale), 0.8, 18)
    roll = np.arctan2(delta[1], delta[0])
    return np.array([0.0, 0.0, roll, *(shift * distance / focal), np.log(distance)])


def bounded_fit(start, residual, limits, iterations):
    guess = np.asarray(start, dtype=float)
    lo, hi = np.asarray(limits)
    offsets = np.eye(len(guess)) * 1e-4
    costs = residual(guess)
    damping = 0.05
    for _ in range(iterations):
        derivatives = np.column_stack([(residual(guess + offset) - costs) / 1e-4 for offset in offsets])
        normal = derivatives.T @ derivatives + damping * np.eye(len(guess))
        update = np.linalg.solve(normal, -(derivatives.T @ costs))
        proposed = np.clip(guess + update, lo, hi)
        changed = residual(proposed)
        if changed @ changed < costs @ costs:
            guess, costs = proposed, changed
            damping = max(0.001, damping * 0.5)
        else:
            damping *= 8.0
    return guess


def dimensions(observation):
    width, height = observation["width"], observation["height"]
    return 1.3 * width, np.array([width * 0.5, height * 0.5])


def fit_camera(observation, vertices):
    points = np.asarray(observation["landmarks"])
    confidence = np.asarray(observation["confidence"])
    intrinsics = dimensions(observation)
    start = initial_pose(points, intrinsics)
    eye_width = np.linalg.norm(points[45] - points[36])
    weights = np.sqrt(np.maximum(0.0, confidence[ANCHORS])) / max(8.0, eye_width) * 10.0
    limits = ([-0.8, -1.2, -0.8, -5, -5, -0.2], [0.8, 1.2, 0.8, 5, 5, 3.1])
    def residual(pose):
        return ((project(vertices[ANCHORS], pose, intrinsics) - points[ANCHORS]) * weights[:, None]).ravel()
    return bounded_fit(start, residual, limits, iterations=11), (intrinsics, points, confidence, eye_width), limits


def fit_codes(fixed, basis, pose, features, bounds, limits, ridge, iterations):
    intrinsics, points, confidence, eye_width = features
    weight = np.sqrt(np.maximum(0.0, confidence[POINTS])) / max(8.0, eye_width) * 10.0
    selected = basis[:, POINTS]
    def residual(parameters):
        codes = parameters[6:]
        vertices = fixed[POINTS] + np.einsum("a,apc->pc", codes, selected)
        projected = project(vertices, parameters[:6], intrinsics)
        return np.r_[((projected - points[POINTS]) * weight[:, None]).ravel(), ridge * codes]
    start = np.r_[pose, np.zeros(len(basis))]
    new_limits = (np.r_[limits[0], np.full(len(basis), bounds[0])],
                  np.r_[limits[1], np.full(len(basis), bounds[1])])
    optimum = bounded_fit(start, residual, new_limits, iterations)
    return optimum[:6], optimum[6:]


def neutral_codes(model, observations):
    results = []
    for observation in observations:
        if observation["landmarks"] is not None:
            pose, features, limits = fit_camera(observation, model.neutral)
            _, codes = fit_codes(model.neutral, model.identity, pose, features, (-2, 2), limits, 0.30, 10)
            results.append(codes)
    return np.median(results, axis=0) if len(results) >= 3 else None


def infer(model, observation, identity, gate):
    if observation["landmarks"] is None or identity is None:
        return None, "missing_landmarks_or_neutral", 0.0, 0.0
    import time

    fixed = model.neutral + np.einsum("a,apc->pc", identity, model.identity)
    begin = time.perf_counter_ns()
    pose, features, limits = fit_camera(observation, fixed)
    fitted_pose = time.perf_counter_ns()
    pose, coefficients = fit_codes(fixed, model.expressions, pose, features, (0, 1), limits, 0.18, 15)
    end = time.perf_counter_ns()
    intrinsics, points, confidence, eye_width = features
    fitted = fixed + np.einsum("a,apc->pc", coefficients, model.expressions)
    camera_ms = (fitted_pose - begin) / 1e6
    solve_ms = (end - fitted_pose) / 1e6
    if gate and (eye_width < 8 or np.median(confidence[ANCHORS]) < .35):
        return None, "low_anchor_confidence", camera_ms, solve_ms
    errors = np.linalg.norm(project(fitted[POINTS], pose, intrinsics) - points[POINTS], axis=1)
    if gate and np.median(errors) > 0.12 * eye_width:
        return None, "reprojection_residual", camera_ms, solve_ms
    return coefficients, "accepted", camera_ms, solve_ms
