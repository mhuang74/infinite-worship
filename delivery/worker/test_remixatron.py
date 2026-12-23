import json
import os
import tempfile
import unittest
import wave

import numpy as np
import soundfile as sf
import unittest.mock as mock

from jukebox import AnalysisInputError, InfiniteJukebox
from jukebox import remixatron
from jukebox.remixatron import (
    _align_beat_cache,
    _build_jump_candidates,
    _cluster_from_synced_features,
    _cluster_score,
    _combine_affinity,
    _normalized_laplacian,
    _normalize_embedding,
    _path_affinity,
    _segment_stats_from_labels,
    _smooth_affinity,
)


def _write_wav(path, samples, sample_rate=44100):
    arr = (np.clip(samples, -1.0, 1.0) * 32767.0).astype("<i2")
    with wave.open(path, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(arr.tobytes())


class TestLinearAlgebraHelpers(unittest.TestCase):
    def test_smooth_affinity_is_exact_symmetric_and_preserves_diagonal(self):
        R = np.array(
            [
                [1.0, 2.0, 3.0, 4.0],
                [9.0, 5.0, 6.0, 7.0],
                [8.0, 0.5, 9.0, 10.0],
                [1.5, 2.5, 3.5, 11.0],
            ]
        )
        result = _smooth_affinity(R, size=3)
        self.assertTrue(np.array_equal(result, result.T))
        self.assertTrue(np.array_equal(np.diag(result), np.diag(R)))

    def test_smooth_affinity_rejects_non_square(self):
        with self.assertRaises(ValueError):
            _smooth_affinity(np.zeros((2, 3)))

    def test_normalized_laplacian_handles_isolated_vertex(self):
        A = np.array(
            [
                [0.0, 1.0, 0.0],
                [1.0, 0.0, 0.0],
                [0.0, 0.0, 0.0],
            ]
        )
        L = _normalized_laplacian(A)
        self.assertTrue(np.isfinite(L).all())
        self.assertTrue(np.array_equal(L, L.T))
        self.assertTrue(np.array_equal(L[2, :], np.zeros(3)))
        self.assertTrue(np.array_equal(L[:, 2], np.zeros(3)))

    def test_normalized_laplacian_rejects_nonfinite(self):
        with self.assertRaises(ValueError):
            _normalized_laplacian(np.array([[0.0, np.nan], [np.nan, 0.0]]))

    def test_normalized_laplacian_of_zero_affinity_is_zero(self):
        L = _normalized_laplacian(np.zeros((4, 4)))
        self.assertTrue(np.array_equal(L, np.zeros((4, 4))))

    def test_normalize_embedding_zero_norm_rows_become_zero(self):
        evecs = np.array([[1.0, 0.0], [0.0, 0.0], [3.0, 4.0]])
        Cnorm = np.cumsum(evecs**2, axis=1) ** 0.5
        X = _normalize_embedding(evecs, Cnorm, 2)
        self.assertTrue(np.isfinite(X).all())
        self.assertTrue(np.array_equal(X[1], np.zeros(2)))
        self.assertTrue(np.allclose(X[0], [1.0, 0.0]))


class TestAffinityGuards(unittest.TestCase):
    def test_all_equal_path_distances_produce_finite_affinity(self):
        Msync = np.zeros((4, 6))
        R_path = _path_affinity(Msync)
        self.assertTrue(np.isfinite(R_path).all())
        self.assertTrue(np.array_equal(np.diag(R_path), np.zeros(6)))
        A = _combine_affinity(np.zeros((6, 6)), R_path)
        self.assertTrue(np.isfinite(A).all())
        self.assertTrue(np.allclose(A, R_path))

    def test_zero_mu_denominator_leaves_finite_affinity(self):
        A = _combine_affinity(np.zeros((4, 4)), np.zeros((4, 4)))
        self.assertTrue(np.isfinite(A).all())
        self.assertTrue(np.array_equal(A, np.zeros((4, 4))))

    def test_nonfinite_path_distance_is_rejected(self):
        with self.assertRaises(AnalysisInputError):
            _path_affinity(np.array([[0.0, np.nan, 1.0], [0.0, 0.0, 1.0]]))


class TestSegmentStats(unittest.TestCase):
    def test_trailing_single_segment_is_counted(self):
        ratio, min_segment_len = _segment_stats_from_labels([0, 0, 1, 1, 2])
        self.assertEqual(min_segment_len, 1)
        self.assertEqual(ratio, 1.0)

    def test_class_alias_matches_module_helper(self):
        self.assertEqual(
            InfiniteJukebox._segment_stats_from_labels([0, 0, 1, 1, 2]),
            _segment_stats_from_labels([0, 0, 1, 1, 2]),
        )


class TestClusterScore(unittest.TestCase):
    def test_cluster_count_is_multiplicative(self):
        score_3 = _cluster_score(3, 0.5, 2.0, 2)
        score_6 = _cluster_score(6, 0.5, 2.0, 2)
        self.assertAlmostEqual(score_3, 3.0)
        self.assertAlmostEqual(score_6, 6.0)

    def test_ratio_above_four_is_not_capped(self):
        self.assertAlmostEqual(_cluster_score(10, 0.4, 6.0, 2), 24.0)
        self.assertAlmostEqual(_cluster_score(10, 0.4, 12.0, 2), 48.0)

    def test_single_beat_orphan_scaler_is_point_eight(self):
        self.assertAlmostEqual(_cluster_score(4, 0.5, 3.0, 1), 4.8)
        self.assertAlmostEqual(_cluster_score(4, 0.5, 3.0, 2), 6.0)

    def test_class_alias_matches_module_helper(self):
        self.assertEqual(
            InfiniteJukebox._cluster_score(5, 0.25, 3.0, 1),
            _cluster_score(5, 0.25, 3.0, 1),
        )


class TestJumpCandidates(unittest.TestCase):
    def _make_beats(self, n=10):
        beats = []
        for i in range(n):
            beats.append(
                {
                    "id": i,
                    "cluster": 0,
                    "segment": 0,
                    "is": 0,
                    "start": float(i),
                    "duration": 1.0,
                }
            )
        return beats

    def test_candidates_exclude_target_and_same_segment_in_ascending_order(self):
        beats = self._make_beats(10)
        for cid in (1, 5, 9):
            beats[cid]["cluster"] = 1
            beats[cid]["segment"] = cid
        beats[5]["segment"] = 0  # same segment as beat 0 -> excluded

        _build_jump_candidates(beats)

        self.assertEqual(beats[0]["jump_candidates"], [9])
        self.assertNotIn(1, beats[0]["jump_candidates"])

    def test_arrival_order_is_ascending(self):
        beats = self._make_beats(10)
        for cid in (1, 5, 9):
            beats[cid]["cluster"] = 1
            beats[cid]["segment"] = cid

        _build_jump_candidates(beats)

        self.assertEqual(beats[0]["jump_candidates"], [5, 9])

    def test_single_segment_song_yields_empty_lists_without_raising(self):
        beats = self._make_beats(6)
        _build_jump_candidates(beats)
        for beat in beats:
            self.assertEqual(beat["jump_candidates"], [])


class TestSpectralRobustness(unittest.TestCase):
    def test_short_songs_and_constant_features_do_not_raise(self):
        for B in range(2, 9):
            with self.subTest(B=B):
                Csync = np.vstack(
                    [
                        np.arange(B, dtype=float),
                        np.arange(B, dtype=float) ** 2,
                        np.ones(B),
                    ]
                )
                Msync = np.vstack(
                    [np.arange(B, dtype=float) * 0.5, np.arange(B, dtype=float)]
                )
                clusters, seg_ids = _cluster_from_synced_features(
                    Csync, Msync, 0
                )
                self.assertIsInstance(clusters, int)
                self.assertGreaterEqual(clusters, 1)
                self.assertEqual(len(seg_ids), B)

        for B in (9, 10, 20):
            with self.subTest(constant_B=B):
                Csync = np.ones((4, B))
                Msync = np.vstack([np.arange(B, dtype=float)])
                clusters, seg_ids = _cluster_from_synced_features(
                    Csync, Msync, 0
                )
                self.assertIsInstance(clusters, int)
                self.assertGreaterEqual(clusters, 1)
                self.assertEqual(len(seg_ids), B)

    def test_varying_features_for_longer_songs_cluster_validly(self):
        for B in (9, 10, 12):
            with self.subTest(B=B):
                x = np.arange(B, dtype=float)
                Csync = np.vstack([x, np.sin(x), np.cos(x)])
                Msync = np.vstack([x * 0.25, np.sin(x)])
                clusters, seg_ids = _cluster_from_synced_features(
                    Csync, Msync, 0
                )
                self.assertIsInstance(clusters, int)
                self.assertGreaterEqual(clusters, 1)
                self.assertEqual(len(seg_ids), B)

    def test_zero_affinity_graph_returns_one_cluster_all_zero_labels(self):
        Csync = np.ones((3, 6))
        Msync = np.ones((2, 6))
        zeros = np.zeros((6, 6))
        for requested in (0, 2):
            with self.subTest(requested=requested):
                with mock.patch.object(
                    remixatron, "_recurrence_affinity", return_value=zeros
                ), mock.patch.object(
                    remixatron, "_path_affinity", return_value=zeros
                ):
                    clusters, seg_ids = _cluster_from_synced_features(
                        Csync, Msync, requested
                    )
                self.assertEqual(clusters, 1)
                self.assertTrue(
                    np.array_equal(seg_ids, np.zeros(6, dtype=int))
                )

    def test_fixed_cluster_count_validation(self):
        Csync = np.vstack([np.arange(5.0), np.arange(5.0) ** 2])
        Msync = np.vstack([np.arange(5.0)])
        for bad in (0.5, "2", -1, 6, True):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    _cluster_from_synced_features(Csync, Msync, bad)


class TestInputValidation(unittest.TestCase):
    def test_silent_audio_after_trim_raises_before_features(self):
        # Digital silence is left untrimmed by librosa.effects.trim(ref=np.max);
        # the post-trim peak check must reject it before CQT/KMeans.
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "silent.wav")
            _write_wav(path, np.zeros(44100))
            with mock.patch.object(remixatron.librosa, "cqt") as cqt:
                with self.assertRaises(AnalysisInputError) as ctx:
                    InfiniteJukebox(filename=path)
            self.assertIn("silent", str(ctx.exception).lower())
            cqt.assert_not_called()

    def test_too_short_audio_raises_before_features(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "short.wav")
            _write_wav(path, np.ones(1000) * 0.1)
            with mock.patch.object(remixatron.librosa, "cqt") as cqt:
                with self.assertRaises(AnalysisInputError) as ctx:
                    InfiniteJukebox(filename=path)
            self.assertIn("short", str(ctx.exception).lower())
            cqt.assert_not_called()

    def test_max_duration_raises_before_features(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "long.wav")
            rng = np.random.default_rng(0)
            _write_wav(path, rng.normal(0, 0.1, size=44100))
            with mock.patch.object(remixatron.librosa, "cqt") as cqt:
                with self.assertRaises(AnalysisInputError) as ctx:
                    InfiniteJukebox(filename=path, max_duration_seconds=0.5)
            self.assertIn("limit", str(ctx.exception).lower())
            cqt.assert_not_called()

    def test_malformed_nonempty_starting_beat_cache_raises_value_error(self):
        bad_caches = [
            np.array([1.0, 2.0]),
            np.zeros((2, 3)),
            np.array([[0.0, 0.0], [np.nan, 0.0]]),
            np.array([[-1.0, 0.0], [0.0, 0.0]]),
            np.array([[1.0, 0.0], [0.5, 0.0]]),
        ]
        for bad in bad_caches:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    InfiniteJukebox(
                        filename="unused",
                        starting_beat_cache=bad,
                    )

    def test_none_cache_runs_without_npy_output(self):
        with tempfile.TemporaryDirectory() as td:
            audio_path = os.path.join(td, "audio")
            rng = np.random.default_rng(1)
            y = rng.normal(0, 0.1, size=(2, 44100)).astype(np.float32)
            downbeats = np.array(
                [[0.05 * i, 1] for i in range(1, 12)], dtype=float
            )

            class _Proc:
                def __call__(self, act):
                    return downbeats

            with mock.patch.object(
                remixatron, "_load_audio", return_value=(y, 44100)
            ), mock.patch.object(
                remixatron.madmom.features,
                "DBNDownBeatTrackingProcessor",
                return_value=_Proc(),
            ), mock.patch.object(
                remixatron.madmom.features,
                "RNNDownBeatProcessor",
                return_value=lambda audio: None,
            ):
                jukebox = InfiniteJukebox(filename=audio_path, clusters=2)

            self.assertFalse(os.path.exists(audio_path + ".npy"))
            self.assertGreaterEqual(len(jukebox.beats), 2)
            self.assertEqual(jukebox.duration, jukebox.trimmed_duration)
            self.assertGreaterEqual(jukebox.source_duration, jukebox.duration)
            for beat in jukebox.beats:
                self.assertIn("jump_candidates", beat)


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


class TestAudioDecoder(unittest.TestCase):
    def _write_soundfile(self, path, frames, channels, sample_rate):
        rng = np.random.default_rng(7)
        shape = (frames,) if channels == 1 else (frames, channels)
        sf.write(path, rng.uniform(-0.1, 0.1, size=shape).astype(np.float32), sample_rate)

    def test_load_audio_decodes_stereo_wav_preserving_shape(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "stereo.wav")
            self._write_soundfile(path, 1000, 2, 44100)
            y, sr = remixatron._load_audio(path)
            self.assertEqual(sr, 44100)
            self.assertEqual(y.shape, (2, 1000))

    def test_load_audio_keeps_mono_wav_one_dimensional(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "mono.wav")
            self._write_soundfile(path, 1000, 1, 44100)
            y, sr = remixatron._load_audio(path)
            self.assertEqual(sr, 44100)
            self.assertEqual(y.shape, (1000,))

    def test_load_audio_resamples_48k_to_44100_preserving_channels(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "stereo48.wav")
            self._write_soundfile(path, 4800, 2, 48000)
            y, sr = remixatron._load_audio(path)
            self.assertEqual(sr, 44100)
            self.assertEqual(y.shape, (2, 4410))

    def test_load_audio_corrupt_file_raises_analysis_input_error(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "corrupt.mp3")
            with open(path, "wb") as f:
                f.write(b"not audio")
            with self.assertRaises(AnalysisInputError) as ctx:
                remixatron._load_audio(path)
            self.assertIn("could not decode audio", str(ctx.exception))

    def test_preflight_rejects_libsndfile_without_mp3_support(self):
        original = remixatron._DECODER_PREFLIGHT_DONE
        try:
            remixatron._DECODER_PREFLIGHT_DONE = False
            with mock.patch.object(
                remixatron.soundfile, "__libsndfile_version__", "1.0.25"
            ):
                with self.assertRaises(RuntimeError) as ctx:
                    remixatron._ensure_decoder_available()
            self.assertIn("lacks MP3 support", str(ctx.exception))
        finally:
            remixatron._DECODER_PREFLIGHT_DONE = original

    def test_load_audio_logs_audio_loaded_event(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "logged.wav")
            self._write_soundfile(path, 1000, 2, 44100)
            with self.assertLogs("jukebox.remixatron", level="INFO") as captured:
                y, _ = remixatron._load_audio(path)
            payload = None
            for record in reversed(captured.records):
                try:
                    candidate = json.loads(record.getMessage())
                except ValueError:
                    continue
                if candidate.get("event") == "audio_loaded":
                    payload = candidate
                    break
            self.assertIsNotNone(payload)
            self.assertEqual(payload["event"], "audio_loaded")
            self.assertEqual(payload["decoder"], "soundfile")
            self.assertEqual(payload["target_sample_rate"], 44100)
            self.assertEqual(payload["channels"], 2)
            self.assertEqual(payload["frames"], 1000)
            for key in (
                "preflight_ms",
                "decode_ms",
                "resample_ms",
                "elapsed_ms",
                "libsndfile_version",
            ):
                self.assertIn(key, payload)


if __name__ == '__main__':
    unittest.main()
