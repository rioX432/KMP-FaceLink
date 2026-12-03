import unittest

import numpy as np

from _face_geometry_3d_core import project, rotation
from face_geometry_3d import Model, bounded_fit, infer, triangulate


class Geometry3dTest(unittest.TestCase):
    def setUp(self):
        rng = np.random.default_rng(7)
        self.points = rng.uniform((-0.6, -0.4, -0.3), (0.6, 0.8, 0.3), (66, 3))
        self.points[36] = [-0.5, 0, 0]
        self.points[45] = [0.5, 0, 0]

    def test_triangulation_recovers_monocular_depth_from_multiple_views(self):
        calibration = np.array([[416, 0, 160], [0, 416, 160], [0, 0, 1]])
        views = []
        for yaw in (-0.4, -0.2, 0.0, 0.22, 0.40):
            extrinsic = np.c_[rotation((0.05, yaw, 0.02)), np.array([0, 0, 3.0])]
            camera = calibration @ extrinsic
            homogeneous = np.c_[self.points, np.ones(66)] @ camera.T
            pixels = homogeneous[:, :2] / homogeneous[:, 2, None]
            views.append((camera, {"landmarks": pixels.tolist(), "confidence": np.ones(66).tolist()}))
        recovered, reproj = triangulate(views)
        np.testing.assert_allclose(recovered, self.points, atol=1e-9)
        self.assertLess(reproj, 1e-9)

    def test_monocular_fit_recovers_expression_with_unknown_pose(self):
        expression = np.zeros((4, 66, 3))
        expression[0, [8, 55, 64], 1] = 0.25
        expression[1, [43, 44], 1] = 0.26
        expression[2, [37, 38], 1] = 0.26
        expression[3, [58, 62], 1] = -0.26
        identity = np.zeros((1, 66, 3))
        identity[0, 58:63, 0] = 0.025
        expected = np.array([0.47, 0.24, 0.65, 0.72])
        neutral = Model(self.points, identity, expression)
        face = self.points + identity[0] + np.einsum("a,apc->pc", expected, expression)
        pose = (0.13, -0.29, -0.12, 0.08, -0.06, 1.22)
        pixels = project(face, np.array(pose), (416, np.array([160, 160])))
        observation = {"landmarks": pixels.tolist(), "confidence": np.ones(66).tolist(), "width": 320, "height": 320}
        result, reason, _, _ = infer(neutral, observation, np.array([1.0]), True)
        self.assertEqual(reason, "accepted")
        np.testing.assert_allclose(result, expected, atol=0.045)

    def test_monocular_fit_rejects_nonfinite_samples_and_invalid_size(self):
        model = Model(self.points, np.zeros((1, 66, 3)), np.zeros((4, 66, 3)))
        pixels = project(self.points, np.array([0, 0, 0, 0, 0, 1.1]), (416, np.array([160, 160])))
        observation = {"landmarks": pixels, "confidence": np.ones(66), "width": 320, "height": 320}
        low_confidence_nan = pixels.copy()
        low_confidence_nan[8, 0] = np.nan
        confidence = np.ones(66)
        confidence[8] = 0
        anchor_confidence_nan = np.ones(66)
        anchor_confidence_nan[27] = np.nan
        for drift in (
            {"width": 0},
            {"confidence": anchor_confidence_nan},
            {"landmarks": low_confidence_nan, "confidence": confidence},
            {"confidence": np.zeros(66)},
        ):
            with self.subTest(drift=list(drift)), self.assertRaises(ValueError):
                infer(model, {**observation, **drift}, np.zeros(1))
        missing, reason, _, _ = infer(model, {"landmarks": None}, np.zeros(1))
        self.assertIsNone(missing)
        self.assertEqual("missing_landmarks_or_neutral", reason)

    def test_triangulation_rejects_repeated_camera_center_and_no_evidence(self):
        calibration = np.array([[416, 0, 160], [0, 416, 160], [0, 0, 1]])
        camera = calibration @ np.c_[np.eye(3), np.array([0, 0, 3])]
        homogeneous = np.c_[self.points, np.ones(66)] @ camera.T
        observation = {"landmarks": homogeneous[:, :2] / homogeneous[:, 2, None], "confidence": np.ones(66)}
        with self.assertRaisesRegex(ValueError, "distinct camera centers"):
            triangulate([(camera, observation)] * 3)
        shifted = [calibration @ np.c_[np.eye(3), np.array([x, 0, 3])] for x in (-1, 0, 1)]
        with self.assertRaisesRegex(ValueError, "positive"):
            triangulate([(matrix, {**observation, "confidence": np.zeros(66)}) for matrix in shifted])
        consecutive_depths = [calibration @ np.c_[np.eye(3), np.array([0, 0, depth])] for depth in (3, 4, 5)]
        collinear = {"landmarks": np.full((66, 2), 160.0), "confidence": np.ones(66)}
        with self.assertRaisesRegex(ValueError, "nonparallel"):
            triangulate([(matrix, collinear) for matrix in consecutive_depths])

    def test_bounded_fit_respects_bounds_even_with_no_descent(self):
        visited = []

        def objective(values):
            visited.extend(values)
            return np.zeros(1)

        np.testing.assert_array_equal(bounded_fit([5], objective, ([-1], [1]), 3), [1])
        np.testing.assert_allclose(bounded_fit([5], lambda value: value - .25, ([-1], [1]), 10), [.25], atol=1e-6)
        self.assertTrue(all(-1 <= value <= 1 for value in visited))


if __name__ == "__main__":
    unittest.main()
