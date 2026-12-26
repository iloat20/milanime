import unittest

from unified_weights import (
    CategoryReference,
    ReferenceScale,
    WordfreqReference,
    default_scale,
    length_bucket,
    pooled_reference,
)


class UnifiedWeightsTest(unittest.TestCase):
    def test_reference_scale_is_monotonic_and_roundtrip(self):
        scale = ReferenceScale.load()
        weights = [1, 100, 1_000, 10_000, 84_154, 250_000, 400_000, 1_000_000]
        zs = [scale.weight_to_zipf(w) for w in weights]
        self.assertEqual(zs, sorted(zs))
        for w, z in zip(weights, zs):
            back = scale.zipf_to_weight(z)
            self.assertAlmostEqual(back, w, delta=max(2, w * 0.01))

    def test_wordfreq_reference_is_monotonic_and_rejects_zero(self):
        ref = WordfreqReference.load()
        self.assertIsNone(ref.calibrate(0.0))
        zs = [ref.calibrate(x) for x in (1.0, 2.5, 4.0, 5.5, 7.0)]
        self.assertTrue(all(z is not None for z in zs))
        self.assertEqual(zs, sorted(zs))

    def test_category_reference_has_length_buckets_and_is_monotonic(self):
        ref = CategoryReference.load()
        self.assertGreater(len(ref.curves), 100)
        self.assertEqual(length_bucket("生活"), "2")
        self.assertEqual(length_bucket("数据库"), "3")
        self.assertEqual(length_bucket("人工智能啊"), "4+")
        self.assertTrue(ref.has("日常高频", "2"))
        self.assertTrue(ref.has("科技流行", "4+"))
        zs = [ref.calibrate("日常高频", x, (), "2") for x in (2.0, 4.0, 6.0)]
        self.assertTrue(all(z is not None for z in zs))
        self.assertEqual(zs, sorted(zs))
        self.assertIsNone(ref.calibrate("不存在的类别", 4.0, (), "2"))

    def test_pooled_reference_is_precision_weighted(self):
        self.assertIsNone(pooled_reference([]))
        self.assertEqual(pooled_reference([(4.0, 1.0), (6.0, 3.0)]), 5.5)
        # 低精度 wordfreq 不得覆盖高精度基础/override 证据。
        self.assertAlmostEqual(pooled_reference([(5.0, 10_000.0), (1.0, 0.001)]), 5.0, places=4)

    def test_default_scale_singleton(self):
        self.assertIs(default_scale(), default_scale())


if __name__ == "__main__":
    unittest.main()