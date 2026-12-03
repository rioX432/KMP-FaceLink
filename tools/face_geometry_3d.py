"""Validated entry points for the experimental OpenSeeFace landmark geometry tools."""

import numpy as np

if __package__:
    from . import _face_geometry_3d_core as core
else:
    import _face_geometry_3d_core as core

Model = core.Model


def _array(value, shape, name):
    array = np.asarray(value, dtype=float)
    if array.shape != shape or not np.isfinite(array).all():
        raise ValueError(f"{name} must be a finite array of shape {shape}")
    return array


def _observation(observation, require_image_size):
    if observation.get("landmarks") is None:
        return {**observation, "landmarks": None}
    points = _array(observation["landmarks"], (66, 2), "landmarks")
    confidence = _array(observation.get("confidence"), (66,), "confidence")
    if np.any(confidence < 0) or not np.any(confidence > 0):
        raise ValueError("confidence must be nonnegative with at least one positive value")
    if require_image_size:
        size = _array([observation.get("width"), observation.get("height")], (2,), "image size")
        if np.any(size <= 0):
            raise ValueError("image width and height must be positive")
        if np.linalg.norm(points[45] - points[36]) < 1e-8:
            raise ValueError("The outer eye landmarks must be distinct")
        return {"landmarks": points, "confidence": confidence, "width": size[0], "height": size[1]}
    return {"landmarks": points, "confidence": confidence}


def _valid_model(model):
    neutral = _array(model.neutral, (66, 3), "neutral shape")
    if np.linalg.norm(neutral[45] - neutral[36]) < 1e-8:
        raise ValueError("The neutral shape must have distinct outer eye points")
    identity = np.asarray(model.identity, dtype=float)
    if identity.ndim != 3:
        raise ValueError("identity basis must have shape (n, 66, 3)")
    identity = _array(identity, (len(identity), 66, 3), "identity basis")
    expressions = _array(model.expressions, (4, 66, 3), "expression basis")
    return Model(neutral, identity, expressions)


def _projection(camera):
    matrix = _array(camera, (3, 4), "camera projection")
    if np.linalg.matrix_rank(matrix[:, :3]) != 3:
        raise ValueError("camera projection must describe a nondegenerate perspective camera")
    return matrix


def triangulate(views, min_confidence=0.28):
    """Return reconstructed points and the median pixel residual before the robust refit."""
    threshold = float(min_confidence)
    if not np.isfinite(threshold) or threshold < 0:
        raise ValueError("min_confidence must be finite and nonnegative")
    checked = [(_projection(camera), _observation(observation, False)) for camera, observation in views]
    centers, rays, above_threshold = [], [], False
    for camera, observation in checked:
        if observation["landmarks"] is None:
            continue
        center = np.linalg.solve(camera[:, :3], -camera[:, 3])
        current = observation["confidence"] > 0
        above_threshold |= bool(np.any(current & (observation["confidence"] >= threshold)))
        if not any(np.allclose(center, prior) for prior in centers):
            centers.append(center)
        direction = np.linalg.solve(camera[:, :3], np.c_[observation["landmarks"], np.ones(66)].T).T
        direction /= np.linalg.norm(direction, axis=1, keepdims=True)
        rays.append((center, current, direction))
    if len(centers) < 3:
        raise ValueError("Triangulation needs three distinct camera centers")
    usable = np.zeros(66, dtype=bool)
    for index, (center, observed, direction) in enumerate(rays):
        for other, measured, other_direction in rays[:index]:
            if not np.allclose(center, other):
                angle = np.linalg.norm(np.cross(direction, other_direction), axis=1)
                usable |= observed & measured & (angle > 1e-5)
    if not usable.all():
        raise ValueError("Each point needs positive evidence from two distinct, nonparallel camera rays")
    if not above_threshold:
        raise ValueError("At least one positive-confidence measurement must meet min_confidence")
    try:
        with np.errstate(divide="raise", invalid="raise", over="raise"):
            points, residual = core.triangulate(checked, threshold)
    except (FloatingPointError, np.linalg.LinAlgError) as exc:
        raise ValueError("Degenerate triangulation or reprojection") from exc
    return _array(points, (66, 3), "triangulated shape"), float(_array(residual, (), "reprojection residual"))


def learn(captures, camera):
    """Build neutral, identity, and expression components from development captures."""
    rows = [(name, _array(labels, (4,), "expression labels"), _array(points, (66, 3), "capture shape"))
            for name, labels, points in captures]
    neutral_names = {name for name, labels, _ in rows if not np.any(labels)}
    if len(neutral_names) < 3 or any(name not in neutral_names for name, _, _ in rows):
        raise ValueError("Development captures need a neutral reference for each of at least three identities")
    labels = np.array([values for _, values, _ in rows])
    if np.any((labels < 0) | (labels > 1)) or np.linalg.matrix_rank(labels) != 4:
        raise ValueError("Expression labels need independent support for four channels in [0, 1]")
    if any(np.linalg.norm(points[45] - points[36]) < 1e-8 for _, _, points in rows):
        raise ValueError("Development shapes must have distinct outer eye points")
    return _valid_model(core.learn(rows, _projection(camera)))


def neutral_codes(model, observations):
    """Estimate identity offsets from a separate neutral sequence."""
    checked = _valid_model(model)
    frames = [_observation(observation, True) for observation in observations]
    codes = core.neutral_codes(checked, frames)
    return _array(codes, (len(checked.identity),), "neutral codes") if codes is not None else None


def infer(model, observation, identity, gate=True):
    """Fit four expression coefficients from a monocular landmark observation."""
    checked = _valid_model(model)
    current = _observation(observation, True)
    offsets = None if identity is None else _array(identity, (len(checked.identity),), "identity code")
    values, reason, pose_ms, solve_ms = core.infer(checked, current, offsets, gate)
    if values is not None:
        values = _array(values, (4,), "expression estimate")
    return values, reason, pose_ms, solve_ms


def bounded_fit(start, residual, limits, iterations):
    """Run the bounded optimizer with a feasible initial state and finite residual."""
    start = np.asarray(start, dtype=float)
    if start.ndim != 1 or not len(start) or not np.isfinite(start).all():
        raise ValueError("start must be a finite nonempty vector")
    lower, upper = _array(limits, (2, len(start)), "limits")
    if np.any(lower > upper):
        raise ValueError("Each lower bound must be at most its upper bound")
    if not isinstance(iterations, int) or iterations < 0:
        raise ValueError("iterations must be a nonnegative integer")
    initial = np.clip(start, lower, upper)
    first = np.asarray(residual(initial), dtype=float)
    if first.ndim != 1 or not len(first) or not np.isfinite(first).all():
        raise ValueError("residual must produce a finite nonempty vector")

    def checked(value):
        feasible = np.clip(value, lower, upper)
        result = _array(residual(feasible), first.shape, "residual")
        overflow = value - feasible
        if np.any(overflow):
            inner = np.clip(feasible - overflow, lower, upper)
            distance = np.linalg.norm(feasible - inner)
            if distance > 0:
                interior = _array(residual(inner), first.shape, "residual")
                return result + (result - interior) * (np.linalg.norm(overflow) / distance)
        return result

    return _array(core.bounded_fit(initial, checked, (lower, upper), iterations), start.shape, "solution")
