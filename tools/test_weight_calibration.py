import importlib.util
import math
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("lexicon") / "calibrate_weight_prior_v1.py"


def load_module():
    spec = importlib.util.spec_from_file_location("cal", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class WeightCalibrationTest(unittest.TestCase):
    def test_pava_merges_only_violations(self):
        mod = load_module()
        self.assertEqual(mod.pava_isotonic([1.0, 2.0, 3.0], [1, 1, 1]), [1.0, 2.0, 3.0])
        out = mod.pava_isotonic([3.0, 1.0, 2.0], [1, 1, 2])
        self.assertAlmostEqual(out[0], 2.0)
        self.assertAlmostEqual(out[1], 2.0)
        self.assertAlmostEqual(out[2], 2.0)

    def test_fit_knots_is_monotone_and_handles_sparse_tail(self):
        mod = load_module()
        pts = [(math.log1p(w), math.log10(w + 1)) for w in (1, 2, 5, 10, 100, 1000, 100000)]
        knots = mod.fit_knots(pts, width=0.5)
        ys = [k[1] for k in knots]
        self.assertTrue(all(b >= a - 1e-12 for a, b in zip(ys, ys[1:])))
        self.assertEqual(sum(int(k[2]) for k in knots), len(pts))

    def test_interpolation_bounds_and_spearman(self):
        mod = load_module()
        knots = [(1.0, 2.0, 1), (3.0, 6.0, 1)]
        self.assertEqual(mod.interpolate_knots(knots, 0), 2.0)
        self.assertAlmostEqual(mod.interpolate_knots(knots, math.exp(2.0) - 1.0), 4.0)
        self.assertGreater(mod.interpolate_knots(knots, 10**9), 6.0 - 1e-9)
        self.assertAlmostEqual(mod.spearman([1, 2, 3, 4], [10, 20, 30, 40]), 1.0)
        self.assertAlmostEqual(mod.spearman([1, 2, 3], [3, 2, 1]), -1.0)


if __name__ == "__main__":
    unittest.main()