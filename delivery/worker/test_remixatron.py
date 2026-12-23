import unittest
import numpy as np

from jukebox import InfiniteJukebox
from jukebox.remixatron import _align_beat_cache


class TestMatrixSymmetrization(unittest.TestCase):
    def setUp(self):
        """Set up test matrices that will be used across multiple tests"""
        self.jukebox = InfiniteJukebox.__new__(InfiniteJukebox)
        self.test_cases = [
            np.array([[1, 2, 3],
                     [4, 5, 6],
                     [7, 8, 9]], dtype=float),
            np.array([[1, 2],
                     [3, 4]], dtype=float),
            np.random.rand(5,5),  # Random 5x5 matrix
        ]
    def test_symmetrize_matrix_output_is_symmetric(self):
        """Test that symmetrize_matrix output is symmetric"""
        for i, test_matrix in enumerate(self.test_cases):
            with self.subTest(test_case=i):
                result = self.jukebox.symmetrize_matrix(test_matrix)
                is_symmetric = np.allclose(result, result.T)
                if not is_symmetric:
                    print(f"\nTest case {i+1} failed symmetry check:")
                    print("Original matrix:")
                    print(test_matrix)
                    print("\nResult matrix:")
                    print(result)
                    print("\nTransposed result matrix:")
                    print(result.T)
                self.assertTrue(is_symmetric,
                              f"symmetrize_matrix output is not symmetric for test case {i+1}")


    def test_symmetrize_matrix_non_square_input(self):
        """Test that symmetrize_matrix properly handles non-square matrices"""
        non_square = np.array([[1, 2, 3], [4, 5, 6]], dtype=float)  # 2x3 matrix
        with self.assertRaises(ValueError):
            self.jukebox.symmetrize_matrix(non_square)


class TestAlignBeatCache(unittest.TestCase):
    def test_shifts_times_and_filters_to_trimmed_span(self):
        cache = np.array(
            [[0.1, 1.0], [0.5, 2.0], [1.0, 3.0], [2.0, 4.0]],
            dtype=float,
        )
        # sr=10, trim samples [2, 12): start 0.2s, trimmed duration 1.0s.
        aligned = _align_beat_cache(cache, np.array([2, 12]), 10)
        np.testing.assert_allclose(aligned, [[0.3, 2.0], [0.8, 3.0]])

    def test_rejects_grid_with_no_beats_inside_trimmed_audio(self):
        cache = np.array([[0.0, 1.0]], dtype=float)
        with self.assertRaises(ValueError):
            _align_beat_cache(cache, np.array([100, 200]), 10)

    def test_rejects_empty_or_non_2d_cache(self):
        with self.assertRaises(ValueError):
            _align_beat_cache(np.array([]), np.array([0, 10]), 10)
        with self.assertRaises(ValueError):
            _align_beat_cache(np.array([1.0, 2.0]), np.array([0, 10]), 10)


if __name__ == '__main__':
    unittest.main()
