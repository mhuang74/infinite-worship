"""Build-time numba JIT cache prebake for the analysis worker image.

Runs the full InfiniteJukebox analysis path on tiny synthetic WAVs so
numba writes its compiled-overload cache (`.nbi`/`.nbc`) ahead of time.
The image ships the resulting directory; handler.py seeds it into the
writable NUMBA_CACHE_DIR (/tmp/numba_cache) at cold start.

Run with NUMBA_CACHE_DIR pointing at an empty scratch dir and
NUMBA_CPU_NAME=generic (NUMBA_CPU_FEATURES="") so the cache is portable
across Lambda host CPUs. CPU name/features are part of numba's cache key;
runtime must set the same values (Dockerfile ENV does).
"""

import os
import tempfile

import numpy as np
import soundfile as sf

from jukebox import InfiniteJukebox


def _run_case(path, beats):
    InfiniteJukebox(filename=path, starting_beat_cache=beats, clusters=4)


def main():
    rng = np.random.default_rng(0)
    with tempfile.TemporaryDirectory() as td:
        # 48 kHz stereo exercises the resample path; 44.1 kHz mono exercises
        # the no-resample path. 20 s is long enough for every feature/cqt/
        # recurrence-clustering numba function in the analysis pipeline.
        for name, sr, channels in (
            ("stereo48.wav", 48000, 2),
            ("mono44.wav", 44100, 1),
        ):
            path = os.path.join(td, name)
            shape = (sr * 20,) if channels == 1 else (sr * 20, channels)
            samples = rng.uniform(-0.1, 0.1, size=shape).astype(np.float32)
            sf.write(path, samples, sr)
            beats = np.array(
                [[0.5 * i, 1] for i in range(1, 30)], dtype=float
            )
            _run_case(path, beats)


if __name__ == "__main__":
    main()
