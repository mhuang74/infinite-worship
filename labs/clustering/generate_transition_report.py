#!/usr/bin/env python3
"""Generate the jump-transition smoothness report for v1 vs fixed v2 clustering.

Reads the clustering demo data directory (meta.json, old/, new/, audio/) and
writes docs/reports/clustering-transition-smoothness.{json,html} by default.
No worker, database, or R2 dependency: acoustic descriptors are computed from
the local demo audio with librosa.
"""
import argparse
import html
import json
import math
import os
import statistics
from datetime import datetime, timezone

import numpy as np

try:
    import librosa
except ImportError as exc:  # pragma: no cover - environment error path
    raise SystemExit(
        "Missing dependency 'librosa'; run with the worker Python environment "
        "(needs librosa, numpy, scipy)."
    ) from exc

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEFAULT_DATA_DIR = os.environ.get(
    "IW_DEMO_DATA",
    os.path.expanduser("~/InfiniteWorship/prototypes/iw-clustering-demo/data"),
)
DEFAULT_OUT_JSON = os.path.join(
    REPO_ROOT, "docs", "reports", "clustering-transition-smoothness.json"
)
DEFAULT_OUT_HTML = os.path.join(
    REPO_ROOT, "docs", "reports", "clustering-transition-smoothness.html"
)

METRICS = ["H", "Hctx", "T", "M", "E", "R", "TSI"]
SR = 22050
HOP = 512
N_FFT = 2048
MIN_JUMP_BEATS = 8
CROSSFADE_BEATS = 4

CSS = """
:root { color-scheme: light; }
body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif; max-width: 1180px; margin: 0 auto; padding: 24px 18px 56px; line-height: 1.5; color: #172033; background: #fff; }
h1 { font-size: 1.7rem; margin: 0 0 4px; letter-spacing: -0.01em; }
h2 { font-size: 1.25rem; margin: 34px 0 10px; }
h3 { font-size: 1.02rem; margin: 22px 0 6px; }
.meta { color: #64748b; font-size: 0.9rem; margin: 0 0 18px; }
.callout { background: #fff7ed; border: 1px solid #fdba74; border-left: 5px solid #ea580c; border-radius: 8px; padding: 14px 18px; margin: 18px 0; }
.callout p { margin: 6px 0; }
.callout strong.bad { color: #b91c1c; }
.stat-grid { display: grid; grid-template-columns: repeat(4, minmax(0,1fr)); gap: 10px; margin: 14px 0 18px; }
.stat { background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px; padding: 12px 14px; }
.stat .n { font-size: 1.35rem; font-weight: 700; color: #b91c1c; }
.stat .l { font-size: 0.82rem; color: #64748b; margin-top: 2px; }
.metric-grid { display: grid; grid-template-columns: repeat(2, minmax(0,1fr)); gap: 10px; }
.metric { border: 1px solid #e2e8f0; border-radius: 8px; padding: 10px 13px; background: #fff; }
.metric b { color: #0f172a; }
.metric code { font-size: 0.9em; }
.muted { color: #64748b; font-size: 0.86rem; }
.table-wrap { overflow-x: auto; }
.chart-wrap { overflow-x: auto; margin: 12px 0 6px; border: 1px solid #e2e8f0; border-radius: 8px; padding: 8px 6px; background: #fff; }
.chart-wrap svg { display: block; min-width: 900px; max-width: 100%; }
table { border-collapse: collapse; width: 100%; margin: 10px 0 8px; font-variant-numeric: tabular-nums; font-size: 0.9rem; }
th, td { border: 1px solid #dbe2ea; padding: 6px 8px; text-align: left; vertical-align: top; }
th { background: #f1f5f9; font-weight: 600; white-space: nowrap; }
td.num, th.num { text-align: right; white-space: nowrap; }
td.song { white-space: normal; min-width: 150px; }
td.tsi { font-weight: 600; }
td.tsi.down { color: #b91c1c; }
td.tsi.up { color: #15803d; }
td.tsi.flat { color: #475569; }
.delta { font-weight: 400; color: #64748b; }
.legend { display: flex; flex-wrap: wrap; gap: 8px 16px; align-items: center; font-size: 0.86rem; color: #475569; margin: 6px 0; }
.swatch { display: inline-block; width: 12px; height: 12px; border-radius: 2px; vertical-align: -1px; margin-right: 5px; }
pre.code { background: #0f172a; color: #e2e8f0; padding: 12px 14px; border-radius: 8px; overflow-x: auto; font-size: 0.86rem; line-height: 1.45; }
code { background: #f1f5f9; padding: 1px 4px; border-radius: 3px; font-size: 0.92em; }
ul.method { margin-top: 6px; }
ul.method li { margin-bottom: 5px; }
.footer-note { border-top: 1px solid #e2e8f0; margin-top: 30px; padding-top: 12px; color: #64748b; font-size: 0.86rem; }
@media (max-width: 760px) { .stat-grid { grid-template-columns: repeat(2, minmax(0,1fr)); } .metric-grid { grid-template-columns: 1fr; } }
"""


def _parse_args(argv=None):
    parser = argparse.ArgumentParser(
        description="Regenerate the v1 vs fixed-v2 jump transition smoothness report."
    )
    parser.add_argument(
        "--data-dir",
        default=os.environ.get(
            "IW_DEMO_DATA",
            os.path.expanduser("~/InfiniteWorship/prototypes/iw-clustering-demo/data"),
        ),
        help="Demo data directory with meta.json, old/, new/, audio/.",
    )
    parser.add_argument("--out-json", default=DEFAULT_OUT_JSON)
    parser.add_argument("--out-html", default=DEFAULT_OUT_HTML)
    return parser.parse_args(argv)


def _load_json_file(path, label):
    if not os.path.isfile(path):
        raise SystemExit(f"Missing required input: {label} ({path})")
    if not os.access(path, os.R_OK):
        raise SystemExit(f"Unreadable required input: {label} ({path})")
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except Exception as exc:
        raise SystemExit(f"Unreadable required input: {label} ({path}): {exc}") from exc


def _validate_segments(data, path, label):
    if not isinstance(data, dict):
        raise SystemExit(f"{label}: expected a JSON object ({path})")
    segments = data.get("segments")
    if not isinstance(segments, list) or not segments:
        raise SystemExit(f"{label}: missing non-empty 'segments' ({path})")
    for pos, beat in enumerate(segments):
        if not isinstance(beat, dict):
            raise SystemExit(f"{label}: beat {pos} is not an object ({path})")
        if beat.get("id") != pos:
            raise SystemExit(
                f"{label}: beat id {beat.get('id')!r} at position {pos} is not sequential ({path})"
            )
        for key in ("start", "duration", "cluster"):
            if key not in beat:
                raise SystemExit(f"{label}: beat {pos} missing '{key}' ({path})")
        try:
            start = float(beat["start"])
            duration = float(beat["duration"])
        except (TypeError, ValueError) as exc:
            raise SystemExit(
                f"{label}: beat {pos} has non-numeric start/duration ({path})"
            ) from exc
        if not math.isfinite(start) or not math.isfinite(duration) or duration < 0:
            raise SystemExit(
                f"{label}: beat {pos} has invalid start/duration ({path})"
            )
        candidates = beat.get("jump_candidates", [])
        if candidates is None:
            candidates = []
        if not isinstance(candidates, list):
            raise SystemExit(
                f"{label}: beat {pos} jump_candidates is not a list ({path})"
            )
        for candidate in candidates:
            if isinstance(candidate, bool) or not isinstance(candidate, int):
                raise SystemExit(
                    f"{label}: beat {pos} has non-integer jump candidate "
                    f"{candidate!r} ({path})"
                )
            if candidate < 0 or candidate >= len(segments):
                raise SystemExit(
                    f"{label}: beat {pos} has out-of-range jump candidate "
                    f"{candidate} ({path})"
                )
    return segments


def load_inputs(data_dir):
    if not os.path.isdir(data_dir):
        raise SystemExit(f"Data directory not found: {data_dir}")
    meta_path = os.path.join(data_dir, "meta.json")
    meta = _load_json_file(meta_path, "meta.json")
    if not isinstance(meta, dict) or not isinstance(meta.get("songs"), list):
        raise SystemExit(f"Invalid meta.json: expected songs[] ({meta_path})")
    if not meta["songs"]:
        raise SystemExit(f"Invalid meta.json: songs[] is empty ({meta_path})")

    songs = []
    for idx, item in enumerate(meta["songs"]):
        if not isinstance(item, dict):
            raise SystemExit(f"Invalid meta.json: songs[{idx}] is not an object ({meta_path})")
        song_id = item.get("song_id")
        title = item.get("title")
        if not isinstance(song_id, str) or not song_id:
            raise SystemExit(f"Invalid meta.json: songs[{idx}] missing song_id ({meta_path})")
        if not isinstance(title, str) or not title:
            raise SystemExit(f"Invalid meta.json: songs[{idx}] missing title ({meta_path})")

        old_path = os.path.join(data_dir, "old", f"{song_id}.json")
        new_path = os.path.join(data_dir, "new", f"{song_id}.json")
        audio_path = os.path.join(data_dir, "audio", song_id)

        old_data = _load_json_file(old_path, f"old analysis for {title}")
        new_data = _load_json_file(new_path, f"new analysis for {title}")
        old_segments = _validate_segments(old_data, old_path, f"old analysis for {title}")
        new_segments = _validate_segments(new_data, new_path, f"new analysis for {title}")
        if len(new_segments) < len(old_segments) + 1:
            raise SystemExit(
                f"Beat-count mismatch for {title}: old has {len(old_segments)} beats, "
                f"new has {len(new_segments)} beats; expected new >= old + 1 ({new_path})"
            )
        if "trim_offset_seconds" not in new_data:
            raise SystemExit(f"new analysis for {title}: missing trim_offset_seconds ({new_path})")
        try:
            trim_offset = float(new_data["trim_offset_seconds"])
        except (TypeError, ValueError) as exc:
            raise SystemExit(
                f"new analysis for {title}: invalid trim_offset_seconds ({new_path})"
            ) from exc
        if not math.isfinite(trim_offset) or trim_offset < 0:
            raise SystemExit(
                f"new analysis for {title}: invalid trim_offset_seconds ({new_path})"
            )
        if not os.path.isfile(audio_path):
            raise SystemExit(f"Missing required audio for {title}: {audio_path}")
        if not os.access(audio_path, os.R_OK):
            raise SystemExit(f"Unreadable required audio for {title}: {audio_path}")
        if os.path.getsize(audio_path) <= 0:
            raise SystemExit(f"Empty required audio for {title}: {audio_path}")

        songs.append(
            {
                "song_id": song_id,
                "title": title,
                "old_path": old_path,
                "new_path": new_path,
                "audio_path": audio_path,
                "old_segments": old_segments,
                "new_segments": new_segments,
                "trim_offset_seconds": trim_offset,
            }
        )
    return songs


def compute_beat_features(audio_path, new_segments, trim_offset, song_title):
    """Compute acoustic descriptors on the shared new beat grid."""
    try:
        y, sr = librosa.load(audio_path, sr=SR, mono=True)
    except Exception as exc:
        raise SystemExit(f"Failed to read audio for {song_title} ({audio_path}): {exc}") from exc
    if y is None or len(y) == 0:
        raise SystemExit(f"Failed to read audio for {song_title} ({audio_path}): empty audio")
    if sr != SR:
        raise SystemExit(f"Unexpected sample rate {sr} for {song_title} ({audio_path})")
    trim_samples = int(round(trim_offset * SR))
    if trim_samples >= len(y):
        raise SystemExit(
            f"trim_offset_seconds={trim_offset} exceeds audio length for "
            f"{song_title} ({audio_path})"
        )
    if trim_samples > 0:
        y = y[trim_samples:]
    if len(y) == 0:
        raise SystemExit(f"Empty trimmed audio for {song_title} ({audio_path})")

    chroma = librosa.feature.chroma_cqt(
        y=y, sr=SR, hop_length=HOP, n_chroma=12, n_octaves=6, bins_per_octave=36
    )
    chroma = np.atleast_2d(np.asarray(chroma, dtype=float))
    mel = librosa.feature.melspectrogram(
        y=y, sr=SR, n_fft=N_FFT, hop_length=HOP, n_mels=64, fmin=40, fmax=8000
    )
    logmel = librosa.power_to_db(np.atleast_2d(np.asarray(mel, dtype=float)))
    mfcc = librosa.feature.mfcc(
        y=y, sr=SR, n_mfcc=20, n_fft=N_FFT, hop_length=HOP
    )
    mfcc = np.atleast_2d(np.asarray(mfcc, dtype=float))
    mfcc = mfcc[1:20]  # coefficients 1..19
    rms = librosa.feature.rms(y=y, hop_length=HOP)
    rms = np.asarray(rms, dtype=float)
    if rms.ndim == 2:
        rms = rms[0]
    rms = rms.reshape(-1)

    frame_count = chroma.shape[1]
    if logmel.shape[1] != frame_count or mfcc.shape[1] != frame_count or len(rms) != frame_count:
        raise SystemExit(f"Feature frame-count mismatch for {song_title} ({audio_path})")
    if frame_count <= 0:
        raise SystemExit(f"No acoustic frames for {song_title} ({audio_path})")

    beat_count = len(new_segments)
    chroma_feat = np.zeros((beat_count, 12), dtype=float)
    logmel_feat = np.zeros((beat_count, 64), dtype=float)
    mfcc_raw = np.zeros((beat_count, 19), dtype=float)
    rms_db = np.zeros(beat_count, dtype=float)
    frame_times = np.arange(frame_count, dtype=float) * HOP / SR

    for pos, beat in enumerate(new_segments):
        start = float(beat["start"])
        end = start + float(beat["duration"])
        f0 = int(np.searchsorted(frame_times, start, side="left"))
        f1 = int(np.searchsorted(frame_times, end, side="left"))
        f0 = max(0, min(f0, frame_count - 1))
        if f1 <= f0:
            f1 = min(frame_count, f0 + 1)
        else:
            f1 = max(f0 + 1, min(f1, frame_count))

        c = np.median(chroma[:, f0:f1], axis=1)
        norm = float(np.linalg.norm(c))
        if norm > 0:
            c = c / norm
        chroma_feat[pos] = c

        lm = np.median(logmel[:, f0:f1], axis=1)
        lm = lm - float(np.mean(lm))
        norm = float(np.linalg.norm(lm))
        if norm > 0:
            lm = lm / norm
        logmel_feat[pos] = lm

        mfcc_raw[pos] = np.median(mfcc[:, f0:f1], axis=1)
        rms_mean = float(np.mean(rms[f0:f1]))
        rms_db[pos] = 20.0 * math.log10(rms_mean + 1e-12)

    mfcc_mean = np.mean(mfcc_raw, axis=0)
    mfcc_std = np.std(mfcc_raw, axis=0)
    mfcc_z = np.zeros_like(mfcc_raw)
    nonzero = mfcc_std > 0
    mfcc_z[:, nonzero] = (mfcc_raw[:, nonzero] - mfcc_mean[nonzero]) / mfcc_std[nonzero]

    return {
        "beat_count": beat_count,
        "chroma": chroma_feat,
        "logmel": logmel_feat,
        "mfcc_z": mfcc_z,
        "rms_db": rms_db,
    }


def _cosine_similarity(a, b):
    na = float(np.linalg.norm(a))
    nb = float(np.linalg.norm(b))
    if na == 0.0 or nb == 0.0:
        return 0.0
    return float(np.dot(a, b) / (na * nb))


def _transition_metrics(i, j, features, version, durations):
    chroma = features["chroma"]
    logmel = features["logmel"]
    mfcc_z = features["mfcc_z"]
    rms_db = features["rms_db"]
    beat_count = features["beat_count"]

    if version == "old":
        fi, fj = i + 1, j + 1
    else:
        fi, fj = i, j
    if not (0 <= fi < beat_count and 0 <= fj < beat_count):
        raise SystemExit(
            f"Internal feature mapping out of range for version {version}: "
            f"beats {i}->{j} map to {fi}->{fj} on grid {beat_count}"
        )

    h = 1.0 - _cosine_similarity(chroma[fi], chroma[fj])
    ci = chroma[fi] if fi == 0 else 0.5 * (chroma[fi - 1] + chroma[fi])
    cj = chroma[fj] if fj + 1 >= beat_count else 0.5 * (chroma[fj] + chroma[fj + 1])
    hctx = 1.0 - _cosine_similarity(ci, cj)
    t = 1.0 - _cosine_similarity(logmel[fi], logmel[fj])
    m = float(np.sqrt(np.mean((mfcc_z[fi] - mfcc_z[fj]) ** 2)))
    e = abs(float(rms_db[fi] - rms_db[fj]))

    n = len(durations)
    dur_i = durations[max(0, i - 3) : i + 1]
    dur_j = durations[j : min(n, j + 4)]
    med_i = float(statistics.median(dur_i))
    med_j = float(statistics.median(dur_j))
    denom = (med_i + med_j) / 2.0
    r = abs(med_i - med_j) / denom if denom != 0.0 else 0.0

    s_h = 1.0 - h
    s_t = 1.0 - min(1.0, t)
    s_e = min(1.0, max(0.0, 1.0 - e / 12.0))
    s_r = min(1.0, max(0.0, 1.0 - r / 0.25))
    tsi = 100.0 * (s_h + s_t + s_e + s_r) / 4.0

    return {
        "H": float(h),
        "Hctx": float(hctx),
        "T": float(t),
        "M": float(m),
        "E": float(e),
        "R": float(r),
        "TSI": float(tsi),
    }


def _edge_rows(segments, features, version):
    durations = [float(beat["duration"]) for beat in segments]
    n = len(segments)
    raw = []
    eligible = []
    for i, beat in enumerate(segments):
        from_start = float(beat["start"])
        for j in beat.get("jump_candidates", []) or []:
            values = _transition_metrics(i, j, features, version, durations)
            is_eligible = abs(j - i) >= MIN_JUMP_BEATS and j < n - CROSSFADE_BEATS
            row = dict(values)
            row.update(
                {
                    "eligible": bool(is_eligible),
                    "weight": float((n - j) ** 2),
                    "from_id": int(i),
                    "to_id": int(j),
                    "from_start": from_start,
                    "to_start": float(segments[j]["start"]),
                }
            )
            raw.append(row)
            if is_eligible:
                eligible.append(row)
    return raw, eligible


def _adjacent_rows(segments, features, version):
    durations = [float(beat["duration"]) for beat in segments]
    rows = []
    for i in range(len(segments) - 1):
        rows.append(_transition_metrics(i, i + 1, features, version, durations))
    return rows


def _values(rows, metric):
    return np.asarray([float(row[metric]) for row in rows], dtype=float)


def _mean_of(values):
    return float(np.mean(values)) if values.size else 0.0


def _median_of(values):
    return float(np.median(values)) if values.size else 0.0


def _percentile_of(values, q):
    return float(np.percentile(values, q)) if values.size else 0.0


def _fraction_of(values, predicate):
    return float(np.mean(predicate(values))) if values.size else 0.0


def _mean_dict(rows):
    return {metric: _mean_of(_values(rows, metric)) for metric in METRICS}


def _median_dict(rows):
    return {metric: _median_of(_values(rows, metric)) for metric in METRICS}


def _summ_dict(rows):
    result = {}
    for metric in METRICS:
        values = _values(rows, metric)
        result[metric] = {
            "mean": _mean_of(values),
            "median": _median_of(values),
            "p10": _percentile_of(values, 10),
            "p25": _percentile_of(values, 25),
            "p75": _percentile_of(values, 75),
            "p90": _percentile_of(values, 90),
            "harsh_gt_0.25": _fraction_of(values, lambda a: a > 0.25),
            "harsh_gt_0.15": _fraction_of(values, lambda a: a > 0.15),
            "harsh_tsi_lt_80": _fraction_of(values, lambda a: a < 80.0),
            "harsh_tsi_lt_70": _fraction_of(values, lambda a: a < 70.0),
        }
    return result


def _weighted_mean_dict(rows):
    if not rows:
        return {metric: 0.0 for metric in METRICS}
    weights = np.asarray([float(row["weight"]) for row in rows], dtype=float)
    total = float(np.sum(weights))
    if total == 0.0:
        return {metric: 0.0 for metric in METRICS}
    result = {}
    for metric in METRICS:
        values = np.asarray([float(row[metric]) for row in rows], dtype=float)
        result[metric] = float(np.sum(values * weights) / total)
    return result


def _build_version_stats(segments, features, version):
    raw, eligible = _edge_rows(segments, features, version)
    adjacent = _adjacent_rows(segments, features, version)
    mean = _mean_dict(raw)
    median = _median_dict(raw)
    adjacent_median = _median_dict(adjacent)
    ratio = {
        metric: (median[metric] / adjacent_median[metric])
        if adjacent_median[metric] != 0.0
        else 0.0
        for metric in METRICS
    }
    stats = {
        "beats": len(segments),
        "clusters": len({beat["cluster"] for beat in segments}),
        "raw_edges": len(raw),
        "eligible_edges": len(eligible),
        "mean": mean,
        "median": median,
        "summ": _summ_dict(raw),
        "eligible_mean": _mean_dict(eligible),
        "eligible_weighted_mean": _weighted_mean_dict(eligible),
        "adjacent_mean": _mean_dict(adjacent),
        "adjacent_median": adjacent_median,
        "ratio_median_to_adjacent": ratio,
    }
    return stats, raw, eligible, adjacent


def _aggregate_version(version_blocks, raw_edges_by_song, adjacent_by_song):
    pooled_edges = [edge for edges in raw_edges_by_song for edge in edges]
    pooled_adjacent = [edge for rows in adjacent_by_song for edge in rows]
    pooled_mean = _mean_dict(pooled_edges)
    pooled_median = _median_dict(pooled_edges)
    pooled_summ = _summ_dict(pooled_edges)
    adjacent_pooled_median = _median_dict(pooled_adjacent)

    song_mean = {
        metric: (
            float(np.mean([block["mean"][metric] for block in version_blocks]))
            if version_blocks
            else 0.0
        )
        for metric in METRICS
    }
    song_median_of_medians = {
        metric: (
            float(np.median([block["median"][metric] for block in version_blocks]))
            if version_blocks
            else 0.0
        )
        for metric in METRICS
    }
    song_weighted_mean = {
        metric: (
            float(
                np.mean(
                    [block["eligible_weighted_mean"][metric] for block in version_blocks]
                )
            )
            if version_blocks
            else 0.0
        )
        for metric in METRICS
    }
    ratio_median_to_adjacent = {
        metric: (
            pooled_median[metric] / adjacent_pooled_median[metric]
            if adjacent_pooled_median[metric] != 0.0
            else 0.0
        )
        for metric in METRICS
    }
    return {
        "total_beats": int(sum(block["beats"] for block in version_blocks)),
        "total_edges": int(len(pooled_edges)),
        "total_clusters": int(sum(block["clusters"] for block in version_blocks)),
        "pooled_mean": pooled_mean,
        "pooled_median": pooled_median,
        "pooled_summ": pooled_summ,
        "adjacent_pooled_median": adjacent_pooled_median,
        "song_mean": song_mean,
        "song_median_of_medians": song_median_of_medians,
        "song_weighted_mean": song_weighted_mean,
        "ratio_median_to_adjacent": ratio_median_to_adjacent,
    }


def _pooled_block(edges):
    return {
        "total_edges": int(len(edges)),
        "pooled_mean": _mean_dict(edges),
        "pooled_median": _median_dict(edges),
        "pooled_summ": _summ_dict(edges),
    }


def _worst_record(title, edge):
    return {
        "song": title,
        "from_id": int(edge["from_id"]),
        "to_id": int(edge["to_id"]),
        "from_start": float(edge["from_start"]),
        "to_start": float(edge["to_start"]),
        "H": float(edge["H"]),
        "Hctx": float(edge["Hctx"]),
        "T": float(edge["T"]),
        "M": float(edge["M"]),
        "E": float(edge["E"]),
        "R": float(edge["R"]),
        "TSI": float(edge["TSI"]),
    }


def _worst_list(records, exclude_beat0=False, limit=8):
    items = []
    for song_idx, title, edge in records:
        if exclude_beat0 and (edge["from_id"] == 0 or edge["to_id"] == 0):
            continue
        items.append(
            (
                float(edge["TSI"]),
                song_idx,
                int(edge["from_id"]),
                int(edge["to_id"]),
                _worst_record(title, edge),
            )
        )
    items.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
    return [item[4] for item in items[:limit]]


def _worst_beat0_record(records):
    items = []
    for song_idx, title, edge in records:
        if edge["from_id"] != 0 and edge["to_id"] != 0:
            continue
        items.append(
            (
                float(edge["TSI"]),
                song_idx,
                int(edge["from_id"]),
                int(edge["to_id"]),
                _worst_record(title, edge),
            )
        )
    if not items:
        return None
    items.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
    return items[0][4]


def build_report(songs):
    song_entries = []
    old_blocks = []
    new_blocks = []
    old_raw_by_song = []
    old_adj_by_song = []
    new_raw_by_song = []
    new_adj_by_song = []
    old_records = []
    new_records = []

    alignment = {
        "aligned": 0,
        "exact_lt_1ms": 0,
        "max_diff_s": 0.0,
        "max_diff_song": None,
    }

    for song_idx, song in enumerate(songs):
        title = song["title"]
        try:
            features = compute_beat_features(
                song["audio_path"],
                song["new_segments"],
                song["trim_offset_seconds"],
                title,
            )
        except SystemExit:
            raise
        except Exception as exc:
            raise SystemExit(
                f"Failed to compute acoustic features for {title} "
                f"({song['audio_path']}): {exc}"
            ) from exc

        old_stats, old_raw, _old_eligible, old_adjacent = _build_version_stats(
            song["old_segments"], features, "old"
        )
        new_stats, new_raw, _new_eligible, new_adjacent = _build_version_stats(
            song["new_segments"], features, "new"
        )

        old_segments = song["old_segments"]
        new_segments = song["new_segments"]
        for i, old_beat in enumerate(old_segments):
            new_idx = i + 1
            if new_idx >= len(new_segments):
                continue
            diff = abs(float(old_beat["start"]) - float(new_segments[new_idx]["start"]))
            alignment["aligned"] += 1
            if diff < 0.001:
                alignment["exact_lt_1ms"] += 1
            if diff > alignment["max_diff_s"]:
                alignment["max_diff_s"] = diff
                alignment["max_diff_song"] = title

        new_pair_set = {(edge["from_id"], edge["to_id"]) for edge in new_raw}
        overlap_edges = sum(
            1
            for edge in old_raw
            if (edge["from_id"] + 1, edge["to_id"] + 1) in new_pair_set
        )
        overlap_pct_old = (
            100.0 * overlap_edges / len(old_raw) if old_raw else 0.0
        )

        song_entries.append(
            {
                "song_id": song["song_id"],
                "title": title,
                "old": old_stats,
                "new": new_stats,
                "overlap_edges": int(overlap_edges),
                "overlap_pct_old": float(overlap_pct_old),
            }
        )
        old_blocks.append(old_stats)
        new_blocks.append(new_stats)
        old_raw_by_song.append(old_raw)
        old_adj_by_song.append(old_adjacent)
        new_raw_by_song.append(new_raw)
        new_adj_by_song.append(new_adjacent)
        old_records.extend((song_idx, title, edge) for edge in old_raw)
        new_records.extend((song_idx, title, edge) for edge in new_raw)

    old_aggregate = _aggregate_version(old_blocks, old_raw_by_song, old_adj_by_song)
    new_aggregate = _aggregate_version(new_blocks, new_raw_by_song, new_adj_by_song)

    all_new_edges = [edge for edges in new_raw_by_song for edge in edges]
    new_beat0_edges = sum(
        1 for edge in all_new_edges if edge["from_id"] == 0 or edge["to_id"] == 0
    )
    new_no0_edges = [
        edge
        for edge in all_new_edges
        if edge["from_id"] != 0 and edge["to_id"] != 0
    ]

    report = {
        "generated": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
        "method": {
            "sr": SR,
            "hop": HOP,
            "min_jump_beats": MIN_JUMP_BEATS,
            "crossfade_beats": CROSSFADE_BEATS,
            "formula_TSI": "100 * mean(S_H, S_T, S_E, S_R)",
            "v1": "Existing production Analysis JSONs in data/old (legacy worker)",
            "v2_fixed": (
                "New worker InfiniteJukebox (fixed: restored v1 affinity smoothing "
                "and uncapped n_clusters * silhouette * ratio scoring) in data/new"
            ),
            "alignment": (
                "old beat i maps to new beat i+1 below the extra v2 lead-in beat 0; "
                "shared acoustic features use the new beat grid; per-version durations are used for R"
            ),
        },
        "metrics": list(METRICS),
        "aggregate": {
            "old": old_aggregate,
            "new": new_aggregate,
            "new_no0": _pooled_block(new_no0_edges),
            "new_beat0_edges": int(new_beat0_edges),
        },
        "songs": song_entries,
        "worst": {
            "worst_edges_old": _worst_list(old_records),
            "worst_edges_new": _worst_list(new_records),
            "worst_edges_new_nonzero": _worst_list(new_records, exclude_beat0=True),
        },
    }
    return report, alignment, _worst_beat0_record(new_records)


# ---------------------------------------------------------------------------
# HTML rendering
# ---------------------------------------------------------------------------


def _esc(value):
    return html.escape(str(value))


def _signed(value, digits):
    if abs(value) < 0.5 * (10 ** -digits):
        return f"{0:.{digits}f}"
    return f"{value:+.{digits}f}"


def _pct_change(old, new, digits=1):
    if old == 0:
        return "n/a" if new != 0 else f"{0:.{digits}f}%"
    return f"{_signed((new - old) / old * 100.0, digits)}%"


def _pts_change(old, new, digits=1):
    return f"{_signed(new - old, digits)} pts"


def _pp_change(old, new, digits=1):
    return f"{_signed((new - old) * 100.0, digits)} pp"


def _row(cells):
    return "<tr>" + "".join(cells) + "</tr>"


def _num_cell(text, extra_class=""):
    cls = "num" + (f" {extra_class}" if extra_class else "")
    return f'<td class="{cls}">{text}</td>'


def _build_chart(songs_sorted):
    axis_x0 = 250.0
    axis_width = 650.0
    row_height = 38
    bar_height = 11
    parts = [
        '<svg role="img" aria-label="Transition Smoothness Index by Song, v1 versus v2 fixed" '
        'viewBox="0 0 1000 540" width="1000" height="540">',
        "<title>Transition Smoothness Index by Song: v1 versus v2 fixed (base remaining-weighted)</title>",
    ]
    for tick in range(0, 101, 20):
        x = axis_x0 + axis_width * tick / 100.0
        parts.append(
            f'<line x1="{x:.1f}" y1="30" x2="{x:.1f}" y2="516" '
            'stroke="#e5e7eb" stroke-width="1"/>'
        )
        parts.append(
            f'<text x="{x:.1f}" y="22" font-size="11" fill="#64748b" '
            f'text-anchor="middle">{tick}</text>'
        )
    parts.append(
        '<text x="250" y="10" font-size="11" fill="#64748b">'
        "Transition Smoothness Index (0–100; higher = smoother)</text>"
    )
    for idx, song in enumerate(songs_sorted, start=1):
        title = song["title"]
        t1 = float(song["old"]["eligible_weighted_mean"]["TSI"])
        t2 = float(song["new"]["eligible_weighted_mean"]["TSI"])
        label_y = 61 + (idx - 1) * row_height
        bar1_y = label_y - 14
        bar2_y = label_y
        short = title if len(title) <= 22 else title[:21] + "…"
        parts.append(
            f'<text x="10" y="{label_y}" font-size="12" fill="#111827">'
            f"<title>{_esc(title)}</title>{idx:02d}  {_esc(short)}</text>"
        )
        w1 = max(0.0, min(100.0, t1)) / 100.0 * axis_width
        parts.append(
            f'<rect x="{axis_x0:.1f}" y="{bar1_y}" width="{w1:.1f}" '
            f'height="{bar_height}" rx="2" fill="#64748b">'
            f"<title>{_esc(title)} — v1 TSI {t1:.1f}</title></rect>"
        )
        parts.append(
            f'<text x="{axis_x0 + w1 + 6:.1f}" y="{bar1_y + 9.5:.1f}" '
            f'font-size="10.5" fill="#475569">{t1:.1f}</text>'
        )
        w2 = max(0.0, min(100.0, t2)) / 100.0 * axis_width
        parts.append(
            f'<rect x="{axis_x0:.1f}" y="{bar2_y}" width="{w2:.1f}" '
            f'height="{bar_height}" rx="2" fill="#dc5a3a">'
            f"<title>{_esc(title)} — v2 fixed TSI {t2:.1f}</title></rect>"
        )
        parts.append(
            f'<text x="{axis_x0 + w2 + 6:.1f}" y="{bar2_y + 9.5:.1f}" '
            f'font-size="10.5" fill="#475569">{t2:.1f}</text>'
        )
    parts.append("</svg>")
    return "\n".join(parts)


def render_html(report, alignment, worst_beat0):
    generated = report["generated"]
    agg = report["aggregate"]
    old_agg = agg["old"]
    new_agg = agg["new"]
    new_no0 = agg["new_no0"]
    songs = report["songs"]
    song_count = len(songs)

    old_w = float(old_agg["song_weighted_mean"]["TSI"])
    new_w = float(new_agg["song_weighted_mean"]["TSI"])
    delta_w = new_w - old_w

    if abs(delta_w) < 0.05:
        verdict_phrase = "v2 fixed and v1 are effectively tied"
        verdict_class = ""
    elif delta_w < 0:
        verdict_phrase = "v2 fixed transitions remain measurably harsher than v1"
        verdict_class = ' class="bad"'
    else:
        verdict_phrase = "v2 fixed transitions are smoother than v1"
        verdict_class = ""

    old_pm_tsi = float(old_agg["pooled_mean"]["TSI"])
    new_pm_tsi = float(new_agg["pooled_mean"]["TSI"])
    old_lt80 = float(old_agg["pooled_summ"]["TSI"]["harsh_tsi_lt_80"]) * 100.0
    new_lt80 = float(new_agg["pooled_summ"]["TSI"]["harsh_tsi_lt_80"]) * 100.0
    old_lt70 = float(old_agg["pooled_summ"]["TSI"]["harsh_tsi_lt_70"]) * 100.0
    new_lt70 = float(new_agg["pooled_summ"]["TSI"]["harsh_tsi_lt_70"]) * 100.0

    lower_w = sum(
        1
        for song in songs
        if float(song["new"]["eligible_weighted_mean"]["TSI"])
        < float(song["old"]["eligible_weighted_mean"]["TSI"])
    )
    higher_w = sum(
        1
        for song in songs
        if float(song["new"]["eligible_weighted_mean"]["TSI"])
        > float(song["old"]["eligible_weighted_mean"]["TSI"])
    )
    lower_p = sum(
        1
        for song in songs
        if float(song["new"]["mean"]["TSI"]) < float(song["old"]["mean"]["TSI"])
    )
    higher_p = sum(
        1
        for song in songs
        if float(song["new"]["mean"]["TSI"]) > float(song["old"]["mean"]["TSI"])
    )
    unchanged_w = song_count - lower_w - higher_w
    unchanged_p = song_count - lower_p - higher_p

    old_edges = int(old_agg["total_edges"])
    new_edges = int(new_agg["total_edges"])
    old_clusters = int(old_agg["total_clusters"])
    new_clusters = int(new_agg["total_clusters"])
    old_eligible = sum(int(song["old"]["eligible_edges"]) for song in songs)
    new_eligible = sum(int(song["new"]["eligible_edges"]) for song in songs)

    overview = [
        "<!doctype html>",
        '<html lang="en">',
        "<head>",
        '<meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        "<title>Jump Transition Smoothness — v1 vs v2 Fixed Clustering</title>",
        f"<style>{CSS}</style>",
        "</head>",
        "<body>",
        "<h1>Jump Transition Smoothness — v1 vs v2 Fixed Clustering</h1>",
        f'<p class="meta">Generated {_esc(generated)} · {song_count} ready Imported Songs · '
        f"{old_edges:,} v1 candidate edges vs {new_edges:,} v2 fixed candidate edges · "
        "acoustic metrics computed from the same source MP3s · v1 legacy vs v2 fixed (post-14b3053)</p>",
    ]
    body = []
    body.append('<div class="callout">')
    body.append('<h2 style="margin-top:0">Verdict</h2>')
    axis_names = [
        ("H", "harmonic shift H"),
        ("Hctx", "context harmonic shift Hctx"),
        ("T", "timbre shift T"),
        ("M", "MFCC distance M"),
        ("E", "loudness jump E"),
        ("R", "local pulse mismatch R"),
    ]
    axis_changes = ", ".join(
        f"{label} <strong>{_pct_change(float(old_agg['pooled_mean'][metric]), float(new_agg['pooled_mean'][metric]))}</strong>"
        for metric, label in axis_names[:-1]
    )
    last_metric, last_label = axis_names[-1]
    axis_changes += (
        f", and {last_label} "
        f"<strong>{_pct_change(float(old_agg['pooled_mean'][last_metric]), float(new_agg['pooled_mean'][last_metric]))}</strong>"
    )
    body.append(
        f"<p><strong{verdict_class}>{verdict_phrase}.</strong> "
        "On eligible candidate edges weighted by the base remaining term, the "
        f"equal-weight Transition Smoothness Index moved from <strong>{old_w:.1f}</strong> to "
        f"<strong>{new_w:.1f}</strong> (<strong>{_signed(delta_w, 1)} points</strong>). "
        f"Pooled mean TSI moved from <strong>{old_pm_tsi:.1f}</strong> to <strong>{new_pm_tsi:.1f}</strong>. "
        f"The share of pooled edges scoring TSI &lt; 80 moved from <strong>{old_lt80:.1f}%</strong> to "
        f"<strong>{new_lt80:.1f}%</strong>, and TSI &lt; 70 from <strong>{old_lt70:.1f}%</strong> to "
        f"<strong>{new_lt70:.1f}%</strong>.</p>"
    )
    body.append(
        f"<p>Pooled acoustic axes moved: {axis_changes} (pooled edge means, v1 → v2 fixed). "
        f"Across Songs, {lower_w}/{song_count} have a lower weighted TSI, {higher_w}/{song_count} "
        f"higher, and {unchanged_w}/{song_count} unchanged (pooled-mean TSI: {lower_p}/{song_count} "
        f"lower, {higher_p}/{song_count} higher, {unchanged_p}/{song_count} unchanged).</p>"
    )
    body.append(
        "<p><strong>Supersedes the pre-fix comparison:</strong> pre-fix v2 had "
        f"<strong>59</strong> total automatic clusters / <strong>3,817</strong> raw candidate edges; "
        f"fixed v2 has <strong>{new_clusters}</strong> total clusters / <strong>{new_edges:,}</strong> "
        f"raw candidate edges. This report supersedes the pre-fix comparison; pre-fix results remain "
        "in git history.</p>"
    )
    body.append("</div>")

    body.append('<div class="stat-grid" aria-label="Headline metrics">')
    body.append(
        f'  <div class="stat"><div class="n">{old_w:.1f} → {new_w:.1f}</div>'
        '<div class="l">TSI, base remaining-weighted (higher = smoother)</div></div>'
    )
    body.append(
        f'  <div class="stat"><div class="n">{_pct_change(float(old_agg["pooled_mean"]["H"]), float(new_agg["pooled_mean"]["H"]))}</div>'
        '<div class="l">harmonic shift H (pooled mean)</div></div>'
    )
    body.append(
        f'  <div class="stat"><div class="n">{old_lt70:.1f}% → {new_lt70:.1f}%</div>'
        '<div class="l">candidate edges with TSI &lt; 70</div></div>'
    )
    body.append(
        f'  <div class="stat"><div class="n">{old_clusters} → {new_clusters}</div>'
        f'<div class="l">total automatic clusters across {song_count} Songs</div></div>'
    )
    body.append("</div>")

    body.append("<h2>What the metrics measure</h2>")
    body.append(
        "<p>Each transition is a candidate edge from departing beat <code>i</code> to landing beat "
        "<code>j</code> in one Analysis JSON. The demo's jump path is a beat-boundary cut "
        "(no crossfade on jumps), so acoustic match at that boundary matters. Beat descriptors are "
        "computed from the same trimmed audio for both versions; old beat <code>i</code> aligns to "
        "new beat <code>i+1</code>.</p>"
    )
    body.append('<div class="metric-grid">')
    body.append(
        '<div class="metric"><b>H · Harmonic shift</b><br>'
        "<code>1 − cos(chroma_i, chroma_j)</code> using the beat-median 12-bin CQT chroma. "
        "0 = identical pitch-class content, 1 = orthogonal. Higher is harsher.</div>"
    )
    body.append(
        '<div class="metric"><b>Hctx · Harmonic context shift</b><br>'
        "<code>1 − cos(mean(chroma<sub>i−1</sub>, chroma_i), mean(chroma_j, chroma<sub>j+1</sub>))</code>"
        ": harmonic content of the two beats <em>before</em> the cut versus the two beats "
        "<em>after</em> landing. 0 = same harmonic context.</div>"
    )
    body.append(
        '<div class="metric"><b>T · Timbre shift</b><br>'
        "<code>1 − cos(logmel_i, logmel_j)</code> using the 64-band log-mel spectral shape "
        "(mean-centered across frequency per beat). 0 = same instrumentation/spectral shape; "
        "higher = more noticeable timbre change.</div>"
    )
    body.append(
        '<div class="metric"><b>E · Loudness jump</b><br>'
        "<code>|RMS<sub>i</sub>(dB) − RMS<sub>j</sub>(dB)|</code>: absolute beat-level loudness "
        "change in dB.</div>"
    )
    body.append(
        '<div class="metric"><b>R · Pulse / tempo mismatch</b><br>'
        "<code>|median(d<sub>i−3..i</sub>) − median(d<sub>j..j+3</sub>)| / mean(...)</code>: "
        "relative local beat-duration change around the cut, reported as %. 0% = same local pulse.</div>"
    )
    body.append(
        '<div class="metric"><b>M · MFCC corroboration</b><br>'
        "Per-Song z-scored MFCC 1–19 RMS distance, reported as a supporting timbre metric "
        "(not part of TSI).</div>"
    )
    body.append("</div>")
    body.append(
        "<p style=\"margin-top:12px\"><strong>Transition Smoothness Index (TSI):</strong> "
        "<code>100 × [ (1−H) + (1−min(1,T)) + clamp(1−E/12,0,1) + clamp(1−R/0.25,0,1) ] / 4</code>. "
        "TSI is 0–100: 100 = identical beat-level transition; lower = rougher. The four axes have "
        "equal weight. <code>E/12</code> maps a 12 dB loudness jump and <code>R/0.25</code> a 25% "
        "local pulse change to zero smoothness on that axis; H and T are already cosine distances "
        "in [0,1].</p>"
    )
    old_ratio_hctx = float(old_agg["ratio_median_to_adjacent"]["Hctx"])
    new_ratio_hctx = float(new_agg["ratio_median_to_adjacent"]["Hctx"])
    body.append(
        '<p class="muted"><strong>Normal adjacent baseline:</strong> for each Song, the median metric '
        "between consecutive beats <code>i → i+1</code> is the normal-continuation reference. "
        "Candidate-pool medians are divided by this baseline to express “× normal beat-to-beat "
        f"shift”. For example, median Hctx rises from <strong>{old_ratio_hctx:.2f}×</strong> to "
        f"<strong>{new_ratio_hctx:.2f}×</strong> normal.</p>"
    )

    body.append("<h2>Aggregate results</h2>")
    body.append(
        f"<h3>All candidate edges (pooled over {old_edges:,} v1 edges and {new_edges:,} v2 fixed edges)</h3>"
    )
    body.append('<div class="table-wrap"><table>')
    body.append(
        '<thead><tr><th>Metric</th><th class="num">v1 → v2 fixed (pooled mean unless noted)</th>'
        '<th class="num">Change</th><th>Note</th></tr></thead><tbody>'
    )
    pooled_rows = [
        (
            "H · harmonic shift",
            f"{float(old_agg['pooled_mean']['H']):.3f} → {float(new_agg['pooled_mean']['H']):.3f}",
            _pct_change(float(old_agg["pooled_mean"]["H"]), float(new_agg["pooled_mean"]["H"])),
            "1−cos(chroma); 0 = identical harmony",
        ),
        (
            "Hctx · harmonic context shift",
            f"{float(old_agg['pooled_mean']['Hctx']):.3f} → {float(new_agg['pooled_mean']['Hctx']):.3f}",
            _pct_change(float(old_agg["pooled_mean"]["Hctx"]), float(new_agg["pooled_mean"]["Hctx"])),
            "two-beat context before vs after cut",
        ),
        (
            "T · timbre shift",
            f"{float(old_agg['pooled_mean']['T']):.3f} → {float(new_agg['pooled_mean']['T']):.3f}",
            _pct_change(float(old_agg["pooled_mean"]["T"]), float(new_agg["pooled_mean"]["T"])),
            "1−cos(log-mel spectral shape)",
        ),
        (
            "M · MFCC z-RMS (supporting)",
            f"{float(old_agg['pooled_mean']['M']):.3f} → {float(new_agg['pooled_mean']['M']):.3f}",
            _pct_change(float(old_agg["pooled_mean"]["M"]), float(new_agg["pooled_mean"]["M"])),
            "standardized MFCC 1–19 distance",
        ),
        (
            "E · loudness jump",
            f"{float(old_agg['pooled_mean']['E']):.2f} → {float(new_agg['pooled_mean']['E']):.2f} dB",
            _pct_change(float(old_agg["pooled_mean"]["E"]), float(new_agg["pooled_mean"]["E"])),
            "|RMS dB difference|",
        ),
        (
            "R · pulse mismatch",
            f"{float(old_agg['pooled_mean']['R']) * 100.0:.2f} → {float(new_agg['pooled_mean']['R']) * 100.0:.2f} %",
            _pct_change(float(old_agg["pooled_mean"]["R"]), float(new_agg["pooled_mean"]["R"])),
            "local 4-beat tempo mismatch",
        ),
        (
            "TSI · mean",
            f"{old_pm_tsi:.1f} → {new_pm_tsi:.1f}",
            _pts_change(old_pm_tsi, new_pm_tsi),
            "engine-independent pooled edges",
        ),
        (
            "TSI · P10 (harsh tail)",
            f"{float(old_agg['pooled_summ']['TSI']['p10']):.1f} → {float(new_agg['pooled_summ']['TSI']['p10']):.1f}",
            _pts_change(float(old_agg["pooled_summ"]["TSI"]["p10"]), float(new_agg["pooled_summ"]["TSI"]["p10"])),
            "lower 10% of candidate edges",
        ),
        (
            "TSI &lt; 80 share",
            f"{old_lt80:.1f} → {new_lt80:.1f}",
            _pp_change(old_lt80 / 100.0, new_lt80 / 100.0),
            "pooled candidate edges",
        ),
        (
            "TSI &lt; 70 share",
            f"{old_lt70:.1f} → {new_lt70:.1f}",
            _pp_change(old_lt70 / 100.0, new_lt70 / 100.0),
            "pooled candidate edges",
        ),
        (
            "H · P90",
            f"{float(old_agg['pooled_summ']['H']['p90']):.3f} → {float(new_agg['pooled_summ']['H']['p90']):.3f}",
            _pct_change(float(old_agg["pooled_summ"]["H"]["p90"]), float(new_agg["pooled_summ"]["H"]["p90"])),
            "worst 10% harmonic shifts",
        ),
        (
            "Hctx · P90",
            f"{float(old_agg['pooled_summ']['Hctx']['p90']):.3f} → {float(new_agg['pooled_summ']['Hctx']['p90']):.3f}",
            _pct_change(float(old_agg["pooled_summ"]["Hctx"]["p90"]), float(new_agg["pooled_summ"]["Hctx"]["p90"])),
            "worst 10% context shifts",
        ),
    ]
    for label, value, change, note in pooled_rows:
        body.append(
            _row(
                [
                    f"<td>{label}</td>",
                    _num_cell(value),
                    _num_cell(change),
                    f'<td class="muted">{note}</td>',
                ]
            )
        )
    body.append("</tbody></table></div>")

    body.append("<h3>Eligible edges weighted by the base remaining term (approximation)</h3>")
    body.append(
        '<p class="muted">Eligible = candidate at least 8 beats away and outside the final 4 beats '
        "(the engine's effective crossfade suffix when no lyrics or Song Sections are active). "
        "Weight = <code>(N − j)²</code>, the base quadratic remaining-runway factor; per-Song "
        f"weighted means are averaged across {song_count} Songs. This is a base-weight approximation, "
        "not an exact simulation: it omits landing-fatigue decay (<code>0.5^count</code>), random "
        "jump probability (0.45), jump-spacing cooldown, Jump-Back-Zone direction rules, and the "
        "actual stochastic draw; lyric/Song Section factors are absent in the demo. Eligible edge "
        f"totals: <strong>{old_eligible:,}</strong> v1 and <strong>{new_eligible:,}</strong> v2 fixed.</p>"
    )
    body.append('<div class="table-wrap"><table>')
    body.append(
        '<thead><tr><th>Metric</th><th class="num">v1 → v2 fixed (weighted mean)</th>'
        '<th class="num">Change</th><th>Note</th></tr></thead><tbody>'
    )
    weighted_rows = [
        ("H · harmonic shift", "H", 3, "", "weighted mean"),
        ("Hctx · harmonic context shift", "Hctx", 3, "", "weighted mean"),
        ("T · timbre shift", "T", 3, "", "weighted mean"),
        ("M · MFCC z-RMS (supporting)", "M", 3, "", "weighted mean"),
        ("E · loudness jump", "E", 2, " dB", "weighted mean"),
        ("R · pulse mismatch", "R", 2, " %", "weighted mean"),
    ]
    for label, metric, digits, unit, note in weighted_rows:
        old_val = float(old_agg["song_weighted_mean"][metric])
        new_val = float(new_agg["song_weighted_mean"][metric])
        display_scale = 100.0 if metric == "R" else 1.0
        value = f"{old_val * display_scale:.{digits}f} → {new_val * display_scale:.{digits}f}{unit}"
        body.append(
            _row(
                [
                    f"<td>{label}</td>",
                    _num_cell(value),
                    _num_cell(_pct_change(old_val, new_val)),
                    f'<td class="muted">{note}</td>',
                ]
            )
        )
    body.append(
        _row(
            [
                "<td>TSI · smoothness index</td>",
                _num_cell(f"{old_w:.1f} → {new_w:.1f}"),
                _num_cell(_pts_change(old_w, new_w)),
                '<td class="muted">weighted mean</td>',
            ]
        )
    )
    body.append("</tbody></table></div>")

    songs_sorted = sorted(
        songs, key=lambda song: float(song["new"]["eligible_weighted_mean"]["TSI"])
    )
    body.append("<h2>Per-Song results (base remaining-weighted eligible edges)</h2>")
    body.append(
        '<p class="muted">Rows sorted by v2 fixed TSI ascending (worst first). Each cell shows '
        "v1 → v2 fixed; the parenthesized number in the TSI cell is the signed change in points. "
        "Chart bars use the same base remaining-weighted per-Song TSI.</p>"
    )
    body.append('<div class="chart-wrap">')
    body.append(
        '<div class="legend"><span><span class="swatch" style="background:#64748b"></span>v1 legacy</span>'
        '<span><span class="swatch" style="background:#dc5a3a"></span>v2 fixed</span></div>'
    )
    body.append(_build_chart(songs_sorted))
    body.append("</div>")

    body.append('<div class="table-wrap"><table>')
    body.append(
        '<thead><tr><th class="num">#</th><th>Song</th><th class="num">Clusters</th>'
        '<th class="num">Candidate edges</th><th class="num">TSI (delta)</th>'
        '<th class="num">H</th><th class="num">Hctx</th><th class="num">T</th>'
        '<th class="num">E</th><th class="num">R</th></tr></thead><tbody>'
    )
    for idx, song in enumerate(songs_sorted, start=1):
        old_side = song["old"]
        new_side = song["new"]
        ow = old_side["eligible_weighted_mean"]
        nw = new_side["eligible_weighted_mean"]
        delta = float(nw["TSI"]) - float(ow["TSI"])
        tsi_class = "down" if delta < 0 else ("up" if delta > 0 else "flat")
        tsi_cell = (
            f"{float(ow['TSI']):.1f} → {float(nw['TSI']):.1f} "
            f'<span class="delta">({_signed(delta, 1)})</span>'
        )
        body.append(
            _row(
                [
                    _num_cell(f"{idx:02d}"),
                    f'<td class="song">{_esc(song["title"])}</td>',
                    _num_cell(f"{old_side['clusters']} → {new_side['clusters']}"),
                    _num_cell(f"{old_side['raw_edges']:,} → {new_side['raw_edges']:,}"),
                    _num_cell(tsi_cell, f"tsi {tsi_class}"),
                    _num_cell(f"{float(ow['H']):.3f} → {float(nw['H']):.3f}"),
                    _num_cell(f"{float(ow['Hctx']):.3f} → {float(nw['Hctx']):.3f}"),
                    _num_cell(f"{float(ow['T']):.3f} → {float(nw['T']):.3f}"),
                    _num_cell(f"{float(ow['E']):.2f} → {float(nw['E']):.2f} dB"),
                    _num_cell(
                        f"{float(ow['R']) * 100.0:.1f} → {float(nw['R']) * 100.0:.1f}%"
                    ),
                ]
            )
        )
    body.append("</tbody></table></div>")

    body.append("<h2>Harshest v2 fixed candidate transitions (excluding lead-in beat 0)</h2>")
    body.append(
        '<p class="muted">These are actual v2 fixed candidate edges, sorted by TSI ascending. '
        "Times are on the analysis timeline (seconds from the start of the trimmed audio); beat IDs "
        "are ordinals in v2 fixed.</p>"
    )
    body.append('<div class="table-wrap"><table>')
    body.append(
        '<thead><tr><th>Song</th><th class="num">Beat IDs</th><th class="num">Start times</th>'
        '<th class="num">TSI</th><th class="num">H</th><th class="num">Hctx</th>'
        '<th class="num">T</th><th class="num">E</th><th class="num">R</th></tr></thead><tbody>'
    )
    for edge in report["worst"]["worst_edges_new_nonzero"]:
        body.append(
            _row(
                [
                    f'<td class="song">{_esc(edge["song"])}</td>',
                    _num_cell(f"{edge['from_id']} → {edge['to_id']}"),
                    _num_cell(f"{float(edge['from_start']):.1f}s → {float(edge['to_start']):.1f}s"),
                    _num_cell(f"{float(edge['TSI']):.1f}", "tsi down"),
                    _num_cell(f"{float(edge['H']):.3f}"),
                    _num_cell(f"{float(edge['Hctx']):.3f}"),
                    _num_cell(f"{float(edge['T']):.3f}"),
                    _num_cell(f"{float(edge['E']):.2f} dB"),
                    _num_cell(f"{float(edge['R']) * 100.0:.1f}%"),
                ]
            )
        )
    body.append("</tbody></table></div>")

    beat0_edges = int(agg["new_beat0_edges"])
    if beat0_edges:
        leadin = (
            "<strong>Lead-in artifact:</strong> fixed v2 includes a new prelude beat 0 (from 0 s to "
            f"the first downbeat). {beat0_edges} candidate edges involve beat 0"
        )
        if worst_beat0 is not None:
            leadin += (
                f", and the worst is <em>{_esc(worst_beat0['song'])}</em> "
                f"<code>{worst_beat0['from_id']} → {worst_beat0['to_id']}</code>: "
                f"TSI {float(worst_beat0['TSI']):.1f}, H {float(worst_beat0['H']):.3f}, "
                f"Hctx {float(worst_beat0['Hctx']):.3f}, T {float(worst_beat0['T']):.3f}, "
                f"E {float(worst_beat0['E']):.2f} dB, R {float(worst_beat0['R']) * 100.0:.1f}%."
            )
        else:
            leadin += "."
    else:
        leadin = (
            "<strong>Lead-in artifact:</strong> no fixed-v2 candidate edges involve the prelude beat 0."
        )
    no0 = new_no0
    no0_lt80 = float(no0["pooled_summ"]["TSI"]["harsh_tsi_lt_80"]) * 100.0
    no0_lt70 = float(no0["pooled_summ"]["TSI"]["harsh_tsi_lt_70"]) * 100.0
    body.append(
        f'<p class="muted">{leadin} Excluding all beat-0 edges leaves v2 fixed at pooled mean TSI '
        f"<strong>{float(no0['pooled_mean']['TSI']):.2f}</strong> "
        f"(median {float(no0['pooled_median']['TSI']):.2f}, P10 "
        f"{float(no0['pooled_summ']['TSI']['p10']):.2f}; TSI &lt; 80 share "
        f"{no0_lt80:.1f}%, TSI &lt; 70 share {no0_lt70:.1f}%), so the prelude beat has limited "
        "effect on the aggregate picture.</p>"
    )

    body.append("<h2>Fix and evidence</h2>")
    body.append(
        "The previous report evaluated a pre-fix v2 run whose automatic cluster scorer dropped "
        "the <code>n_clusters</code> factor and capped the segment/cluster ratio at 4. Worker commit "
        "<code>14b3053</code> restored v1 affinity smoothing (time-lag median filter + eigenvector "
        "median filter) and uncapped scoring:"
    )
    body.append(
        '<pre class="code"># pre-fix v2\n'
        "cluster_score = silhouette_avg * min(ratio, 4.0) * orphan_scaler\n\n"
        "# v2 fixed (14b3053; restored v1 affinity smoothing and uncapped scoring)\n"
        "cluster_score = n_clusters * silhouette_avg * ratio * orphan_scaler</pre>"
    )
    overlap_total = sum(int(song["overlap_edges"]) for song in songs)
    overlap_pct_all = 100.0 * overlap_total / old_edges if old_edges else 0.0
    body.append(
        f"<p>Fixed-v2 clustering returns to the v1 scoring shape, with the candidate rule still "
        "<code>(cluster, segment-position, measure-position)</code>. Evidence from this dataset:</p>"
    )
    body.append('<ul class="method">')
    body.append(
        f"<li>Total automatic clusters: <strong>{old_clusters} → {new_clusters}</strong>; mean per Song "
        f"<strong>{old_clusters / song_count:.1f} → {new_clusters / song_count:.1f}</strong>.</li>"
    )
    body.append(
        f"<li>Raw candidate edges: <strong>{old_edges:,} → {new_edges:,}</strong>; eligible edges "
        f"under the base remaining-weight rule: <strong>{old_eligible:,} → {new_eligible:,}</strong>.</li>"
    )
    body.append(
        f"<li>Overlap after beat alignment: <strong>{overlap_total:,} / {old_edges:,}</strong> "
        f"(<strong>{overlap_pct_all:.1f}%</strong>) of old edges mapped as "
        "<code>(i+1, j+1)</code> are present in fixed-v2 raw candidate pools.</li>"
    )
    body.append(
        "<li>The candidate rule remains <code>(cluster, segment-position, measure-position)</code>: "
        "cluster labels still determine which beats share candidate pools, so restored affinity "
        "smoothing and uncapped cluster scoring change both the number of clusters and the "
        "transitions offered.</li>"
    )
    body.append("</ul>")

    body.append("<h2>Method and limitations</h2>")
    body.append('<ul class="method">')
    body.append(
        f"<li><strong>Corpus:</strong> {song_count} ready Imported Songs from the demo dataset; "
        "v1 legacy = existing production Analysis JSONs in <code>data/old</code> (legacy worker); "
        "v2 fixed = new worker <code>InfiniteJukebox</code> output after commit <code>14b3053</code> "
        "in <code>data/new</code>, run on the same downloaded MP3s.</li>"
    )
    body.append(
        "<li><strong>Audio features:</strong> librosa on trimmed mono 22.05 kHz, hop 512: "
        "12-bin CQT chroma (6 octaves, 36 bins/octave), 64-band log-mel (40–8000 Hz, "
        "<code>n_fft=2048</code>), 20 MFCCs (coefficients 1–19 z-scored per Song), RMS. "
        "Beat feature = median over frames in <code>[start, start+duration)</code>; "
        "RMS dB = <code>20·log10(mean RMS)</code>.</li>"
    )
    if alignment["aligned"] > 0:
        alignment_text = (
            "v2 fixed emits one extra prelude beat (beat 0); old beat <code>i</code> maps to new beat "
            "<code>i+1</code>. Shared acoustic descriptors use the new beat grid so the v1/v2 fixed "
            "comparison isolates clustering/candidate selection; per-version beat durations are used "
            f"for R. {alignment['exact_lt_1ms']:,} / {alignment['aligned']:,} aligned starts differ "
            "by under 1 ms"
        )
        if alignment["max_diff_song"]:
            alignment_text += (
                f"; max difference {alignment['max_diff_s'] * 1000.0:.0f} ms in "
                f"<em>{_esc(alignment['max_diff_song'])}</em>"
            )
        alignment_text += ". The extra prelude beat 0 is included in raw aggregates and reported separately."
    else:
        alignment_text = (
            "v2 fixed emits one extra prelude beat (beat 0); old beat <code>i</code> maps to new beat "
            "<code>i+1</code>. Shared acoustic descriptors use the new beat grid; per-version beat "
            "durations are used for R. The extra prelude beat 0 is included in raw aggregates and "
            "reported separately."
        )
    body.append(f"<li><strong>Alignment:</strong> {alignment_text}</li>")
    body.append(
        "<li><strong>Edge sets:</strong> all <code>jump_candidates</code> entries are evaluated for "
        "the pooled table; the base remaining-weighted table applies min jump 2 bars = 8 beats and "
        "excludes the final 4 beats (the engine's effective crossfade suffix with no lyrics/sections), "
        "then weights by <code>(N − j)²</code>. It is a base-weight approximation, not an exact "
        "simulation: landing-fatigue decay, jump probability (0.45), jump-spacing cooldown, "
        "Jump-Back-Zone direction rules, and the stochastic draw are not modeled. Lyric/Song Section "
        f"preferences are absent in the demo. Raw edge totals: <strong>{old_edges:,}</strong> v1 and "
        f"<strong>{new_edges:,}</strong> v2 fixed; fixed-v2 beat-0 edges are included in raw "
        "aggregates and reported separately above.</li>"
    )
    body.append(
        "<li><strong>Proxy limitation:</strong> these are acoustic continuity metrics, not a "
        "subjective listening study; equal TSI weights and the 12 dB / 25% saturation points are a "
        "transparent design choice. They are intended to rank transition risk, not to assign a "
        "perceptual absolute score. Beat-level features do not model melody continuation or lyrics.</li>"
    )
    body.append("</ul>")

    body.append(
        '<p class="footer-note">Report data: '
        '<a href="clustering-transition-smoothness.json">docs/reports/clustering-transition-smoothness.json</a>'
        " · HTML: "
        '<a href="clustering-transition-smoothness.html">docs/reports/clustering-transition-smoothness.html</a>. '
        "Generated by <code>python labs/clustering/generate_transition_report.py</code>. "
        "Candidate edge counts use raw <code>jump_candidates</code> from each Analysis JSON; "
        "fixed-v2 beat-0 edges are included in raw aggregates and reported separately above.</p>"
    )
    body.append("</body>")
    body.append("</html>")
    return "\n".join(overview + body) + "\n"


def main(argv=None):
    args = _parse_args(argv)
    songs = load_inputs(args.data_dir)
    report, alignment, worst_beat0 = build_report(songs)
    html_text = render_html(report, alignment, worst_beat0)

    out_dir_json = os.path.dirname(os.path.abspath(args.out_json))
    out_dir_html = os.path.dirname(os.path.abspath(args.out_html))
    os.makedirs(out_dir_json, exist_ok=True)
    os.makedirs(out_dir_html, exist_ok=True)
    try:
        with open(args.out_json, "w", encoding="utf-8") as handle:
            json.dump(report, handle, indent=2, ensure_ascii=False)
            handle.write("\n")
        with open(args.out_html, "w", encoding="utf-8") as handle:
            handle.write(html_text)
    except OSError as exc:
        raise SystemExit(f"Failed to write report outputs: {exc}") from exc

    old_agg = report["aggregate"]["old"]
    new_agg = report["aggregate"]["new"]
    print(f"Wrote {args.out_json}")
    print(f"Wrote {args.out_html}")
    print(
        "weighted TSI: "
        f"{old_agg['song_weighted_mean']['TSI']:.2f} -> "
        f"{new_agg['song_weighted_mean']['TSI']:.2f}; "
        f"pooled mean TSI: {old_agg['pooled_mean']['TSI']:.2f} -> "
        f"{new_agg['pooled_mean']['TSI']:.2f}; "
        f"raw edges: {old_agg['total_edges']} -> {new_agg['total_edges']}"
    )


if __name__ == "__main__":
    main()
