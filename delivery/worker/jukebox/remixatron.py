""" Classes for remixing audio files.
(c) 2017 - Dave Rensin - dave@rensin.com

This module contains classes for remixing audio files. It started
as an attempt to re-create the amazing Infinite Jukebox (http://www.infinitejuke.com)
created by Paul Lamere of Echo Nest.

The InfiniteJukebox class can do it's processing in a background thread and
reports progress via the progress_callback arg. To run in a thread, pass do_async=True
to the constructor. In that case, it exposes an Event named play_ready -- which will
be signaled when the processing is complete. The default mode is to run synchronously.

  Async example:

      def MyCallback(percentage_complete_as_float, string_message):
        print "I am now %f percent complete with message: %s" % (percentage_complete_as_float * 100, string_message)

      jukebox = InfiniteJukebox(filename='some_file.mp3', progress_callback=MyCallback, do_async=True)
      jukebox.play_ready.wait()

      <some work here...>

  Non-async example:

      def MyCallback(percentage_complete_as_float, string_message):
        print "I am now %f percent complete with message: %s" % (percentage_complete_as_float * 100, string_message)

      jukebox = InfiniteJukebox(filename='some_file.mp3', progress_callback=MyCallback, do_async=False)

      <blocks until completion... some work here...>

"""

import io
import json
import logging
import threading
import time
import wave

import librosa
import madmom
import numpy as np
import scipy.linalg
import scipy.ndimage
import sklearn.cluster
import sklearn.metrics
import soundfile
from librosa.util.exceptions import ParameterError


MIN_ANALYSIS_SAMPLES = 2048
_SILENCE_PEAK = 1e-6
_DECODER_PREFLIGHT_DONE = False
LOGGER = logging.getLogger(__name__)


class AnalysisInputError(Exception):
    """Deterministic input/audio failure (undecodable, silent, too short,
    too long, no beats, or insufficient beats). The handler maps this to a
    terminal Song `failed` status with the message as `failure_reason`."""


def _decoder_error_classes():
    return (EOFError, soundfile.SoundFileError)


def _tiny_wav_bytes():
    """Build a valid, tiny in-memory WAV for decoder preflight."""
    buf = io.BytesIO()
    sample_rate = 22050
    samples = (
        np.sin(np.linspace(0.0, 2.0 * np.pi * 440.0 * 1024.0 / sample_rate, 1024))
        * 8000.0
    ).astype("<i2")
    with wave.open(buf, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(samples.tobytes())
    return buf.getvalue()


def _ensure_decoder_available():
    """One-time process decoder preflight.

    A broken decoder backend is infrastructure, not bad audio: raise
    RuntimeError so the handler retries instead of marking songs failed.
    """
    global _DECODER_PREFLIGHT_DONE
    if _DECODER_PREFLIGHT_DONE:
        return
    try:
        version = tuple(
            int(part) for part in soundfile.__libsndfile_version__.split(".")[:2]
        )
    except Exception:
        version = (0, 0)
    if version < (1, 1):
        raise RuntimeError(
            "audio decoder preflight failed: libsndfile "
            f"{soundfile.__libsndfile_version__} lacks MP3 support"
        )
    try:
        y, sample_rate = soundfile.read(
            io.BytesIO(_tiny_wav_bytes()), dtype="float32", always_2d=False
        )
    except Exception as exc:
        raise RuntimeError(f"audio decoder preflight failed: {exc}") from exc
    y = np.asarray(y)
    if y.size == 0 or sample_rate <= 0:
        raise RuntimeError("audio decoder preflight produced no samples")
    _DECODER_PREFLIGHT_DONE = True


def _load_audio(filename):
    started = time.perf_counter()
    _ensure_decoder_available()
    preflight_ms = (time.perf_counter() - started) * 1000.0

    decode_started = time.perf_counter()
    try:
        data, source_sr = soundfile.read(
            filename, dtype="float32", always_2d=False
        )
    except _decoder_error_classes() as exc:
        raise AnalysisInputError(f"could not decode audio: {exc}") from exc
    decode_ms = (time.perf_counter() - decode_started) * 1000.0

    y = np.asarray(data)
    if y.ndim == 2:
        y = y.T  # soundfile (frames, channels) -> librosa convention (channels, frames)

    resample_started = time.perf_counter()
    target_sr = 44100
    if source_sr != target_sr:
        y = librosa.resample(
            y, orig_sr=source_sr, target_sr=target_sr, res_type="soxr_hq"
        )
    resample_ms = (time.perf_counter() - resample_started) * 1000.0

    channels = 1 if y.ndim == 1 else int(y.shape[0])
    LOGGER.info(
        json.dumps(
            {
                "event": "audio_loaded",
                "decoder": "soundfile",
                "libsndfile_version": soundfile.__libsndfile_version__,
                "source_sample_rate": int(source_sr),
                "target_sample_rate": target_sr,
                "channels": channels,
                "frames": int(y.shape[-1]),
                "preflight_ms": round(preflight_ms, 1),
                "decode_ms": round(decode_ms, 1),
                "resample_ms": round(resample_ms, 1),
                "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 1),
            }
        )
    )
    return y, target_sr


def _smooth_affinity(R, size=7):
    """Median-smooth R in the time-lag domain and symmetrize.

    Matches the v1 smoothing path (zero-padded time-lag median filter,
    then averaging off-diagonals) which the legacy analysis used. The
    result is exactly symmetric; the main diagonal is preserved.
    """
    R = np.asarray(R)
    if R.ndim != 2 or R.shape[0] != R.shape[1]:
        raise ValueError("Input matrix must be square for affinity smoothing.")
    smoothed = librosa.segment.timelag_filter(scipy.ndimage.median_filter)(
        R, size=(1, size)
    )
    out = 0.5 * (smoothed + smoothed.T)
    np.fill_diagonal(out, np.diagonal(R))
    return out


def _normalized_laplacian(A):
    """Return the symmetric normalized Laplacian of affinity A.

    Requires a square, finite A. Isolated (zero-degree) vertices get zero
    rows and columns, including the diagonal, instead of dividing by zero.
    """
    A = np.asarray(A)
    if A.ndim != 2 or A.shape[0] != A.shape[1]:
        raise ValueError("Input affinity matrix must be square.")
    if not np.isfinite(A).all():
        raise ValueError("Input affinity matrix must be finite.")
    A = 0.5 * (A + A.T)
    n = A.shape[0]
    degree = A.sum(axis=1)
    inv_sqrt = np.zeros(n, dtype=float)
    positive = degree > 0
    inv_sqrt[positive] = 1.0 / np.sqrt(degree[positive])
    L = np.eye(n, dtype=float) - (inv_sqrt[:, None] * A) * inv_sqrt[None, :]
    L = 0.5 * (L + L.T)
    isolated = ~positive
    if np.any(isolated):
        L[isolated, :] = 0.0
        L[:, isolated] = 0.0
    return np.ascontiguousarray(L)


def _normalize_embedding(evecs, Cnorm, k):
    """Normalize each row of the first k eigenvectors by its k-th cumulative
    norm, setting zero-norm rows to zero."""
    numerator = np.asarray(evecs)[:, :k]
    denom = np.asarray(Cnorm)[:, k - 1:k]
    out = np.zeros_like(numerator, dtype=float)
    np.divide(numerator, denom, out=out, where=denom != 0)
    return out


def _segment_stats_from_labels(labels):
    """Compute the segment/cluster ratio and minimum contiguous run length."""
    labels = list(labels)
    if not labels:
        return 0.0, 0
    segment_lengths = []
    current_label = labels[0]
    current_length = 1
    for label in labels[1:]:
        if label == current_label:
            current_length += 1
        else:
            segment_lengths.append(current_length)
            current_label = label
            current_length = 1
    segment_lengths.append(current_length)
    clusters = len(set(labels))
    ratio = float(len(segment_lengths)) / float(clusters) if clusters else 0.0
    return ratio, min(segment_lengths)


def _build_jump_candidates(beats):
    """Assign `jump_candidates` to each beat dict and return the beat list.

    Candidates share the target beat's (cluster, is, id % 4) group, exclude
    the target ordinal beat and beats in the current beat's segment, and stay
    in ascending id order.
    """
    n = len(beats)
    if n == 0:
        return beats

    groups = {}
    for beat in beats:
        key = (beat["cluster"], beat["is"], beat["id"] % 4)
        groups.setdefault(key, []).append(beat["id"])
    for ids in groups.values():
        ids.sort()

    last_beat = beats[-1]
    last_id = last_beat["id"]
    wrap_target = next(
        (
            b["id"]
            for b in beats
            if b["cluster"] == last_beat["cluster"]
            and b["id"] % 4 == (last_id + 1) % 4
            and b["id"] <= n / 2
        ),
        0,
    )

    for i, beat in enumerate(beats):
        target_id = i + 1 if i < n - 1 else wrap_target
        target = beats[target_id]
        key = (target["cluster"], target["is"], target["id"] % 4)
        beat["jump_candidates"] = [
            cid
            for cid in groups.get(key, [])
            if cid != target_id and beats[cid]["segment"] != beat["segment"]
        ]
    return beats


def _recurrence_affinity(Csync):
    """Build the smoothed recurrence affinity, falling back to zero affinity
    when the graph is too short, degenerate, or empty."""
    B = Csync.shape[1]
    if B < 5:
        R = np.zeros((B, B))
    elif not np.isfinite(Csync).all() or np.unique(Csync, axis=1).shape[1] < 2:
        R = np.zeros((B, B))
    else:
        width = min(3, max(1, (B - 1) // 2 - 1))
        try:
            R = librosa.segment.recurrence_matrix(
                Csync, width=width, mode="affinity", sym=True
            )
        except ParameterError as exc:
            if "Cannot estimate bandwidth from an empty graph" in str(exc):
                R = np.zeros((B, B))
            else:
                raise
    return _smooth_affinity(R, size=7)


def _path_affinity(Msync):
    """Build the temporal path affinity from synced MFCC features."""
    path_distance = np.sum(np.diff(Msync, axis=1) ** 2, axis=0)
    if not np.isfinite(path_distance).all():
        raise AnalysisInputError("audio features are not finite")
    sigma = max(float(np.median(path_distance)), np.finfo(np.float64).eps)
    path_sim = np.exp(-np.minimum(path_distance / sigma, 745.0))
    return np.diag(path_sim, k=1) + np.diag(path_sim, k=-1)


def _combine_affinity(Rf, R_path):
    """Combine recurrence and path affinities with a guarded mu weighting."""
    deg_path = np.sum(R_path, axis=1)
    deg_rec = np.sum(Rf, axis=1)
    denom = float(np.sum((deg_path + deg_rec) ** 2))
    if denom == 0.0 or not np.any(deg_rec > 0):
        mu = 0.0
    else:
        mu = float(deg_path.dot(deg_path + deg_rec) / denom)
    A = mu * Rf + (1.0 - mu) * R_path
    if not np.isfinite(A).all():
        raise AnalysisInputError("audio similarity graph is not finite")
    return A


def _cluster_score(n_clusters, silhouette_avg, ratio, min_segment_len):
    """Score an automatic cluster candidate (v1 formula, uncapped ratio)."""
    orphan_scaler = 0.8 if min_segment_len == 1 else 1.0
    return orphan_scaler * n_clusters * silhouette_avg * ratio


def _select_best_clusters(evecs, Cnorm, progress=None):
    """Choose the best automatic cluster count and labels."""
    B = evecs.shape[0]
    best_score = -np.inf
    best_cluster_size = 1
    best_labels = np.zeros(B, dtype=int)

    for n_clusters in range(min(48, B - 1), 1, -1):
        if progress is not None:
            progress(0.51, "Testing a cluster value of %d..." % n_clusters)
        X = _normalize_embedding(evecs, Cnorm, n_clusters)
        clusterer = sklearn.cluster.KMeans(
            n_clusters=n_clusters, max_iter=300, random_state=0, n_init=20
        )
        cluster_labels = clusterer.fit_predict(X)
        if len(np.unique(cluster_labels)) != n_clusters:
            continue
        try:
            silhouette_avg = sklearn.metrics.silhouette_score(X, cluster_labels)
        except ValueError:
            continue
        if not np.isfinite(silhouette_avg):
            continue
        ratio, min_segment_len = _segment_stats_from_labels(
            cluster_labels.tolist()
        )
        cluster_score = _cluster_score(
            n_clusters, silhouette_avg, ratio, min_segment_len
        )
        if cluster_score > best_score:
            best_score = cluster_score
            best_cluster_size = n_clusters
            best_labels = cluster_labels

    return int(best_cluster_size), best_labels


def _cluster_from_synced_features(Csync, Msync, requested_clusters, progress=None):
    """Cluster beats from synced CQT/MFCC features.

    Returns `(clusters, seg_ids)` where `seg_ids` has one label per beat.
    """
    B = Csync.shape[1]
    if Msync.shape[1] != B:
        raise AnalysisInputError("audio has too few beats to analyze")

    auto = requested_clusters == 0
    if not auto:
        if isinstance(requested_clusters, bool) or not isinstance(
            requested_clusters, (int, np.integer)
        ):
            raise ValueError("clusters must be an integer")
        k = int(requested_clusters)
        if not (1 <= k <= B):
            raise ValueError(f"clusters must be between 1 and {B}")
    else:
        k = 0

    if (auto and B < 3) or (not auto and k == 1):
        return 1, np.zeros(B, dtype=int)

    Rf = _recurrence_affinity(Csync)
    R_path = _path_affinity(Msync)
    A = _combine_affinity(Rf, R_path)

    degree = A.sum(axis=1)
    if np.count_nonzero(degree > 0) < 2 or not np.any(A > 0):
        return 1, np.zeros(B, dtype=int)

    L = _normalized_laplacian(A)
    k_max = min(48, B - 1) if auto else k
    _, evecs = scipy.linalg.eigh(
        L, subset_by_index=[0, k_max - 1], check_finite=True
    )
    evecs = scipy.ndimage.median_filter(evecs, size=(9, 1))
    Cnorm = np.cumsum(evecs**2, axis=1) ** 0.5

    if auto:
        return _select_best_clusters(evecs, Cnorm, progress=progress)

    X = _normalize_embedding(evecs, Cnorm, k)
    seg_ids = sklearn.cluster.KMeans(
        n_clusters=k, max_iter=300, random_state=0, n_init=20
    ).fit_predict(X)
    return int(len(np.unique(seg_ids))), seg_ids



def _align_beat_cache(downbeats, trim_index, sample_rate):
    """Shift cached [time, bar_position] rows from untrimmed to trimmed audio.

    SOW beat grids are computed on the original file; InfiniteJukebox trims
    leading/trailing silence before analysis. Remove the leading trim offset
    and keep only beats inside the trimmed span.
    """
    beats = np.asarray(downbeats, dtype=float)
    if beats.ndim != 2 or beats.shape[1] < 2 or beats.shape[0] == 0:
        raise ValueError("cached beat grid must be a non-empty Nx2 array")
    times = beats[:, 0] - float(trim_index[0]) / float(sample_rate)
    trimmed_duration = float(trim_index[1] - trim_index[0]) / float(sample_rate)
    keep = (times >= 0.0) & (times <= trimmed_duration)
    if not np.any(keep):
        raise ValueError("cached beat grid has no beats inside trimmed audio")
    aligned = beats[keep].copy()
    aligned[:, 0] = times[keep]
    return aligned


class InfiniteJukebox(object):

    """ Class to "infinitely" remix a song.

    This class will take an audio file (wav, mp3, ogg, etc) and
    (a) decompose it into individual beats, (b) find the tempo
    of the track, and (c) cluster beats by musical similarity so you can
    automatically 'remix' the song.

    Attributes:

     play_ready: an Event that triggers when the processing/clustering is complete and
                 playback can begin. This is only defined if you pass do_async=True in the
                 constructor.

       duration: the duration (in seconds) of the trimmed track (leading and trailing
                 silence removed). Beat timestamps are on this trimmed timeline.

source_duration: the original decoded duration (in seconds), before trimming.

sample_rate: the sample rate from the audio file. Usually 44100 or 48000.

       clusters: the number of clusters used to group the beats. If you pass in a value, then
                 this will be reflected here. If you let the algorithm decide, then auto-generated
                 value will be reflected here.

          beats: a list of beat dictionaries in normal order. Each beat has:

                         id: the ordinal position of the beat in the song
                      start: the time (in seconds) on the trimmed timeline where this beat occurs
                   duration: the duration (in seconds) of the beat
                    cluster: the cluster that this beat most closely belongs. Beats in the same cluster
                             have similar harmonic (timbre) and chromatic (pitch) characteristics.
                    segment: the segment to which this beat belongs. A 'segment' is a contiguous block of
                             beats that belong to the same cluster.
                  amplitude: the loudness of the beat
                         is: this beat's position within its segment
                   quartile: the quartile of the song this beat belongs to (0-3)
            jump_candidates: a list of other beats in the song to which it is reasonable to jump. Those
                             beats share the target beat's cluster, segment position, and measure position,
                             but are neither the next ordinal beat nor in the current beat's segment.
    """

    def __init__(self, filename, start_beat=0, clusters=0, progress_callback=None,
                 do_async=False, starting_beat_cache=None,
                 starting_beat_cache_untrimmed=False, max_duration_seconds=None):

        """ The constructor for the class. Also starts the processing thread.

            Args:

                filename: the path to the audio file to process
              start_beat: the first beat to play in the file. Defaults to 0.
                clusters: the number of similarity clusters to compute. The DEFAULT value
                          of 0 means that the code will try to automatically find an optimal
                          cluster. If you specify your own value, it MUST be an integer
                          between 1 and the number of beats. Lower values will create more
                          promiscuous jumps. Larger values will create higher quality
                          matches, but run the risk of jumps->0 -- which will just loop the
                          audio sequentially ~forever.
       progress_callback: a callback function that will get periodic status updates as
                          the audio file is processed. MUST be a function that takes 2 args:

                             percent_complete: FLOAT between 0.0 and 1.0
                                      message: STRING with the progress message
        starting_beat_cache: optional precomputed downbeats array of shape (n, 2)
                          containing finite, nonnegative times in nondecreasing order.
                          None means no cache.
        starting_beat_cache_untrimmed: if True, starting_beat_cache times are
                          relative to the untrimmed file and are shifted after trim.
        max_duration_seconds: optional ceiling on the full source duration; longer
                          input raises AnalysisInputError before feature extraction.
        """
        self.__progress_callback = progress_callback
        self.__filename = filename
        self.__start_beat = start_beat
        self.clusters = clusters
        self._extra_diag = ""
        self._starting_beat_cache = self._validate_beat_cache(starting_beat_cache)
        self._starting_beat_cache_untrimmed = starting_beat_cache_untrimmed
        self._max_duration_seconds = max_duration_seconds

        if do_async:
            self.play_ready = threading.Event()
            self.__thread = threading.Thread(target=self.__process_audio)
            self.__thread.start()
        else:
            self.play_ready = None
            self.__process_audio()

    @staticmethod
    def _validate_beat_cache(cache):
        if cache is None:
            return None
        arr = np.asarray(cache, dtype=float)
        if arr.size == 0:
            return None
        if arr.ndim != 2 or arr.shape[1] != 2 or arr.shape[0] == 0:
            raise ValueError("starting_beat_cache must have shape (n, 2)")
        if not np.isfinite(arr).all():
            raise ValueError("starting_beat_cache must be finite")
        if np.any(arr[:, 0] < 0):
            raise ValueError("starting_beat_cache times must be nonnegative")
        if np.any(np.diff(arr[:, 0]) < 0):
            raise ValueError(
                "starting_beat_cache times must be sorted nondecreasing"
            )
        return arr

    def __process_audio(self):

        """ The main audio processing routine for the thread.

        This routine uses Laplacian Segmentation to find and
        group similar beats in the song.

        This code has been adapted from the sample created by Brian McFee at
        https://librosa.github.io/librosa_gallery/auto_examples/plot_segmentation.html#sphx-glr-auto-examples-plot-segmentation-py
        and is based on his 2014 paper published at http://bmcfee.github.io/papers/ismir2014_spectral.pdf
        """

        self.__report_progress(.1, "loading file and extracting raw audio")

        y, sr = _load_audio(self.__filename)
        y = np.asarray(y)
        if y.size == 0:
            raise AnalysisInputError("audio is empty")
        self.sample_rate = sr
        self.source_duration = float(librosa.get_duration(y=y, sr=sr))

        y, trim_index = librosa.effects.trim(y)
        if y.size == 0 or y.shape[-1] < MIN_ANALYSIS_SAMPLES:
            raise AnalysisInputError("audio is too short to analyze")
        if float(np.max(np.abs(y))) <= _SILENCE_PEAK:
            raise AnalysisInputError("audio is silent")

        self.trim_offset_seconds = float(trim_index[0]) / float(sr)
        self.trimmed_duration = float(librosa.get_duration(y=y, sr=sr))
        self.duration = self.trimmed_duration

        if (
            self._max_duration_seconds is not None
            and self.source_duration > self._max_duration_seconds
        ):
            raise AnalysisInputError(
                f"song is {self.source_duration:.0f}s long, over the "
                f"{self._max_duration_seconds}s (10 minute) limit"
            )

        # After the trimmed duration/offset are recorded, convert to mono
        # for beat tracking and feature extraction.
        y = librosa.core.to_mono(y)

        self.__report_progress(.2, "computing pitch data...")

        BINS_PER_OCTAVE = 12 * 3
        N_OCTAVES = 7

        cqt = librosa.cqt(
            y=y,
            sr=sr,
            bins_per_octave=BINS_PER_OCTAVE,
            n_bins=N_OCTAVES * BINS_PER_OCTAVE,
        )
        C = librosa.amplitude_to_db(np.abs(cqt), ref=np.max)

        downbeats = None
        cache = self._starting_beat_cache
        if cache is not None and cache.size > 0:
            if self._starting_beat_cache_untrimmed:
                try:
                    downbeats = _align_beat_cache(cache, trim_index, sr)
                except ValueError as exc:
                    self.__report_progress(
                        .3,
                        f"Cached beat grid unusable ({exc}); finding beats...",
                    )
            else:
                # Already relative to the trimmed audio; expected to be a
                # 2D numpy array of [beat_time_in_sec, bar_position].
                downbeats = cache
            if downbeats is not None:
                self.__report_progress(.3, "Using cached beat grid for this file...")

        if downbeats is None:
            self.__report_progress(
                .3,
                "Running a high precision beat finding algorithm. "
                "This could take up to 2 minutes...",
            )
            proc = madmom.features.DBNDownBeatTrackingProcessor(
                beats_per_bar=[3, 4], fps=100
            )
            act = madmom.features.RNNDownBeatProcessor()(y)
            downbeats = proc(act)

        try:
            downbeats = np.asarray(downbeats, dtype=float)
        except (TypeError, ValueError) as exc:
            raise AnalysisInputError("beat tracking found no beats") from exc
        if (
            downbeats.ndim != 2
            or downbeats.shape[1] != 2
            or downbeats.shape[0] == 0
            or not np.isfinite(downbeats).all()
        ):
            raise AnalysisInputError("beat tracking found no beats")

        btz = librosa.time_to_frames(downbeats[:, 0], sr=sr).astype(int)
        boundaries = np.unique(
            np.clip(
                np.concatenate(([0], btz, [C.shape[1]])),
                0,
                C.shape[1],
            )
        )
        if boundaries.size < 3:
            raise AnalysisInputError("audio has too few beats to analyze")
        B = boundaries.size - 1

        starts = librosa.frames_to_time(boundaries[:-1], sr=sr)
        durations = np.diff(librosa.frames_to_time(boundaries, sr=sr))
        durations[-1] = self.trimmed_duration - starts[-1]
        if (
            not np.isfinite(starts).all()
            or not np.isfinite(durations).all()
            or not np.all(np.diff(starts) > 0)
            or not np.all(starts < self.trimmed_duration)
            or not np.all(durations > 0)
        ):
            raise AnalysisInputError("audio has too few beats to analyze")

        tempo_raw = librosa.feature.tempo(y=y, sr=sr)
        try:
            tempo_candidate = float(np.asarray(tempo_raw).reshape(-1)[0])
        except (IndexError, TypeError, ValueError):
            tempo_candidate = 0.0
        self.tempo = (
            tempo_candidate
            if np.isfinite(tempo_candidate) and tempo_candidate > 0
            else 0.0
        )

        self.__report_progress(.4, "building recurrence matrix...")

        Csync = librosa.util.sync(
            C, boundaries, aggregate=np.median, pad=False
        )
        mfcc = librosa.feature.mfcc(y=y, sr=sr)
        Msync = librosa.util.sync(mfcc, boundaries, pad=False)

        self.__report_progress(.6, "getting amplitudes")
        if hasattr(librosa.feature, "rms"):
            amplitudes = librosa.feature.rms(y=y)
        else:
            amplitudes = librosa.feature.rmse(y=y)
        ampSync = librosa.util.sync(amplitudes, boundaries, pad=False)

        if (
            Csync.shape[1] != B
            or Msync.shape[1] != B
            or ampSync.shape[1] != B
        ):
            raise AnalysisInputError("audio has too few beats to analyze")

        self.__report_progress(.5, "clustering...")
        self.clusters, seg_ids = _cluster_from_synced_features(
            Csync, Msync, self.clusters, progress=self.__report_progress
        )

        # Build beat dictionaries, aligned to the shared boundaries.
        amp_values = ampSync[0].tolist()
        info = []
        last_cluster = -1
        current_segment = -1
        segment_beat = 0
        for i in range(B):
            cluster = int(seg_ids[i])
            if cluster != last_cluster:
                current_segment += 1
                segment_beat = 0
            else:
                segment_beat += 1
            last_cluster = cluster
            info.append(
                {
                    "start": float(starts[i]),
                    "duration": float(durations[i]),
                    "cluster": cluster,
                    "amplitude": float(amp_values[i]),
                    "segment": current_segment,
                    "is": segment_beat,
                    "id": i,
                    "quartile": 0,
                }
            )

        start_beat = self.__start_beat
        if (
            isinstance(start_beat, bool)
            or not isinstance(start_beat, (int, np.integer))
            or start_beat < 0
            or start_beat >= len(info)
            or len(info) - start_beat < 2
        ):
            raise AnalysisInputError("audio has too few beats to analyze")
        start_beat = int(start_beat)

        self.__report_progress(.7, "truncating to fade point...")

        max_amplitude = sum(float(b["amplitude"]) for b in info) / len(info)
        self.max_amplitude = max_amplitude

        fade = len(info) - 1
        for i in range(len(info) - 1, -1, -1):
            if info[i]["amplitude"] >= 0.75 * max_amplitude:
                fade = i
                break
        if fade < start_beat + 1:
            fade = min(len(info) - 1, start_beat + 1)

        beats = info[start_beat:fade + 1]

        self.__report_progress(.8, "computing final beat array...")

        last_cluster = None
        current_segment = -1
        segment_beat = 0
        for new_id, beat in enumerate(beats):
            cluster = beat["cluster"]
            if cluster != last_cluster:
                current_segment += 1
                segment_beat = 0
            else:
                segment_beat += 1
            last_cluster = cluster
            beat["segment"] = current_segment
            beat["is"] = segment_beat
            beat["id"] = new_id
            beat["quartile"] = min(3, (new_id * 4) // len(beats))

        loop_bounds_begin = 0
        self.__report_progress(.9, "building jump candidates...")
        beats = _build_jump_candidates(beats[loop_bounds_begin:])
        self.segments = max(b["segment"] for b in beats) + 1
        self.beats = beats

        self.__report_progress(1.0, "finished processing")

        if self.play_ready:
            self.play_ready.set()

    def __report_progress(self, pct_done, message):

        """ If a reporting callback was passed, call it in order
            to mark progress.
        """
        if self.__progress_callback:
            self.__progress_callback(pct_done, message)

    def __compute_best_cluster_with_sil(self, evecs, Cnorm):

        ''' Attempts to compute optimum clustering

            Uses the silhouette score to pick the best number of clusters.
            See: https://en.wikipedia.org/wiki/Silhouette_(clustering)

            PARAMETERS:
                evecs: Eigen-vectors computed from the segmentation algorithm
                Cnorm: Cumulative normalization of evecs.

            KEY DEFINITIONS:

                  Clusters: buckets of musical similarity
                  Segments: contiguous blocks of beats belonging to the same cluster
                Silhouette: A score given to a cluster that measures how well the cluster
                            members fit together. The value is from -1 to +1. Higher values
                            indicate higher quality.
                   Orphans: Segments with only one beat.

            SUMMARY:

                Candidates are scored by
                    (0.8 if min_segment_len == 1 else 1.0)
                    * n_clusters * silhouette_avg * segment_ratio
                with no ratio cap (restored v1 formula). The candidate
                iteration runs in descending k, so a higher k is preferred
                only as an exact-tie preference (strict score comparison).
        '''

        return _select_best_clusters(evecs, Cnorm, progress=self.__report_progress)

    def __segment_stats_from_labels(self, labels):
        ''' Computes the segment/cluster ratio and min segment size value given an array
            of labels. '''
        return _segment_stats_from_labels(labels)

    def __add_log(self, line):
        """Convenience method to add debug logging info for later"""

        self._extra_diag += line + "\n"

    # Module-level pure helpers are also exposed on the class for callers
    # that tests/pattern-match the historical instance-method style.
    _smooth_affinity = staticmethod(_smooth_affinity)
    _normalized_laplacian = staticmethod(_normalized_laplacian)
    _normalize_embedding = staticmethod(_normalize_embedding)
    _segment_stats_from_labels = staticmethod(_segment_stats_from_labels)
    _cluster_score = staticmethod(_cluster_score)
    _build_jump_candidates = staticmethod(_build_jump_candidates)
