# Analysis Worker Lambda — container image (ADR-0001/0004).
# Built by GitHub Actions on merge to main and pushed to ECR (ADR-0004);
# see ops/infra/worker.tf for the Lambda wiring (reserved concurrency 2).
#
# GOTCHA (bit us during the #18 port): madmom's git HEAD declares
# scipy>=1.13/numpy 2.x, which breaks the pinned numpy==1.24.3/scipy==1.11.3
# stack librosa 0.10.1 needs. Install madmom with --no-deps and keep the pins.
FROM public.ecr.aws/lambda/python:3.11

# The audio decoder is the libsndfile vendored inside the `soundfile` wheel
# (1.2.0, MP3-capable); no ffmpeg/ffprobe or system libsndfile is needed.
# The Lambda base image is Amazon Linux 2 — yum, not dnf (dnf: command not found).
# git: pip needs it to clone madmom from GitHub (requirements.txt + Dockerfile
# both install madmom @ git+...). gcc: madmom's Cython extensions compile at
# install time.
RUN yum install -y git gcc && \
    yum clean all

COPY requirements.txt ${LAMBDA_TASK_ROOT}/

# numba (via librosa) writes JIT cache files NEXT to the cached .py in
# site-packages __pycache__ — read-only under Lambda's /var/task + /var/lang.
# Without this every analysis dies at librosa.load with
# "cannot cache function '__o_fold': no locator available" (RuntimeError from
# numba's cache locator). /tmp is the only writable dir in Lambda — and numba's
# cache locator needs the dir to be writable even on a hit, so the prebaked
# cache lives read-only at /var/task/numba_cache and handler.py copies it into
# /tmp/numba_cache at cold start.
# NUMBA_CPU_NAME/NUMBA_CPU_FEATURES are part of numba's cache key: build and
# runtime must agree, and "generic" makes the baked cache portable across
# Lambda host CPUs (measured no slowdown vs host-specific codegen).
ENV NUMBA_CACHE_DIR=/tmp/numba_cache \
    NUMBA_CPU_NAME=generic \
    NUMBA_CPU_FEATURES=""

RUN pip install --no-cache-dir \
      numpy==1.24.3 scipy==1.11.3 \
      boto3 "psycopg[binary]" && \
    # setuptools<81: librosa 0.10.1 still imports pkg_resources (removed in 81)
    pip install --no-cache-dir "setuptools<81" && \
    # Cython is madmom's build dep; --no-build-isolation keeps its build from
    # pulling numpy>2 sources (needs a full toolchain AND would ABI-mismatch
    # the pinned numpy 1.24.3 runtime). madmom lives ONLY here — it is
    # deliberately absent from requirements.txt so pip never rebuilds it
    # inside an isolated env (that rebuild pulls numpy>2 sources and fails).
    pip install --no-cache-dir "cython<3" && \
    pip install --no-cache-dir --no-deps --no-build-isolation \
      madmom@git+https://github.com/CPJKU/madmom && \
    pip install --no-cache-dir --only-binary=soundfile -r ${LAMBDA_TASK_ROOT}/requirements.txt && \
    python -c "import soundfile; v = tuple(map(int, soundfile.__libsndfile_version__.split('.')[:2])); assert v >= (1, 1), f'libsndfile {soundfile.__libsndfile_version__} lacks MP3 support'"

COPY handler.py ${LAMBDA_TASK_ROOT}/
COPY reaper.py ${LAMBDA_TASK_ROOT}/
COPY jukebox/ ${LAMBDA_TASK_ROOT}/jukebox/
COPY prebake_numba_cache.py ${LAMBDA_TASK_ROOT}/

# Prebake the numba JIT cache so cold starts skip the ~20 s of LLVM
# compilation the first librosa call would otherwise do.
#
# numba's cache index stores (st_mtime, st_size) of the source .py file and
# rejects the whole index on mismatch. Docker/ECR image tar round-trips floor
# mtimes to whole seconds (build keeps sub-second precision), which made every
# Lambda cold start miss despite matching CPU/LLVM cache keys. Floor source
# mtimes to whole seconds BEFORE prebaking so build-time and runtime stamps
# both match the runtime's integer mtime.
RUN python -c "import os; [os.utime(p, (int(os.stat(p).st_atime), int(os.stat(p).st_mtime))) for root in ('/var/lang/lib/python3.11/site-packages', '${LAMBDA_TASK_ROOT}/jukebox') for dp, _, fs in os.walk(root) for p in (os.path.join(dp, f) for f in fs) if p.endswith('.py')]" && \
    mkdir -p /tmp/numba_build && \
    NUMBA_CACHE_DIR=/tmp/numba_build python ${LAMBDA_TASK_ROOT}/prebake_numba_cache.py && \
    mkdir -p ${LAMBDA_TASK_ROOT}/numba_cache && \
    cp -r /tmp/numba_build/. ${LAMBDA_TASK_ROOT}/numba_cache/ && \
    rm -rf /tmp/numba_build

CMD ["handler.lambda_handler"]
