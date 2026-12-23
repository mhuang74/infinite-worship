#!/usr/bin/env python3
"""Regenerate fixed clustering (v2 fixed) demo analyses + meta.json into IW_DEMO_DATA."""
import json
import os
import statistics
import sys
import time
from concurrent.futures import ProcessPoolExecutor, as_completed
from datetime import datetime, timezone
from itertools import groupby

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
WORKER_DIR = os.path.join(REPO_ROOT, "delivery", "worker")
DATA_DIR = os.environ.get(
    "IW_DEMO_DATA",
    os.path.expanduser("~/InfiniteWorship/prototypes/iw-clustering-demo/data"),
)
sys.path.insert(0, WORKER_DIR)


def _run_count(labels):
    return [len(list(g)) for _, g in groupby(labels)]


def analyze_one(song_id):
    from jukebox import InfiniteJukebox
    import handler

    t0 = time.time()
    jb = InfiniteJukebox(
        filename=os.path.join(DATA_DIR, "audio", song_id),
        max_duration_seconds=600,
    )
    elapsed = time.time() - t0
    data = handler._to_analysis_json(jb, song_id)
    labels = [beat["cluster"] for beat in data["segments"]]
    data["source_duration"] = jb.source_duration
    data["trimmed_duration"] = jb.trimmed_duration
    data["trim_offset_seconds"] = jb.trim_offset_seconds
    data["clusters"] = int(jb.clusters)
    data["segments_count"] = len(_run_count(labels))
    return song_id, elapsed, data


def segment_stats(beats):
    runs = _run_count([b["cluster"] for b in beats])
    return {
        "segments": len(runs),
        "orphans": sum(1 for r in runs if r == 1),
        "min": min(runs) if runs else 0,
        "median": statistics.median(runs) if runs else 0,
        "max": max(runs) if runs else 0,
    }


def jump_stats(beats):
    jumpable = sum(1 for b in beats if b.get("jump_candidates"))
    total = sum(len(b.get("jump_candidates") or []) for b in beats)
    return jumpable, total


def main():
    meta_path = os.path.join(DATA_DIR, "meta.json")
    with open(meta_path) as f:
        meta = json.load(f)
    songs = meta["songs"]
    song_ids = [s["song_id"] for s in songs]

    results = {}
    t_start = time.time()
    with ProcessPoolExecutor(max_workers=4) as ex:
        futs = {ex.submit(analyze_one, sid): sid for sid in song_ids}
        for fut in as_completed(futs):
            sid, elapsed, data = fut.result()
            results[sid] = (elapsed, data)
            print(f"done {sid[:16]} {elapsed:.1f}s", flush=True)

    # Write new analyses
    os.makedirs(os.path.join(DATA_DIR, "new"), exist_ok=True)
    for sid, (_, data) in results.items():
        with open(os.path.join(DATA_DIR, "new", f"{sid}.json"), "w") as f:
            json.dump(data, f)
    print(f"all analyses done in {time.time() - t_start:.1f}s", flush=True)

    from sklearn.metrics import adjusted_rand_score

    new_songs = []
    for song in songs:
        sid = song["song_id"]
        old = json.load(open(os.path.join(DATA_DIR, "old", f"{sid}.json")))
        elapsed, new = results[sid]
        old_beats = old["segments"]
        new_beats = new["segments"]
        aligned_new = new_beats[1:]
        n_aligned = min(len(old_beats), len(aligned_new))
        old_al = old_beats[:n_aligned]
        new_al = aligned_new[:n_aligned]

        old_clusters = len({b["cluster"] for b in old_beats})
        new_clusters = len({b["cluster"] for b in new_beats})
        new_selected = int(new["clusters"])
        old_seg = segment_stats(old_al)
        new_seg = segment_stats(new_al)
        old_jumpable, old_cands = jump_stats(old_al)
        new_jumpable, new_cands = jump_stats(new_al)
        start_diffs = [abs(a["start"] - b["start"]) for a, b in zip(old_al, new_al)]
        ari = adjusted_rand_score(
            [b["cluster"] for b in old_al], [b["cluster"] for b in new_al]
        )
        stats = {
            "song_id": sid,
            "title": song["title"],
            "duration_s_old": old["duration"],
            "duration_s_new": new["duration"],
            "tempo_bpm_old": old["tempo"],
            "tempo_bpm_new": new["tempo"],
            "source_duration_s_new": new["source_duration"],
            "trim_offset_s_new": new["trim_offset_seconds"],
            "beats_old": len(old_beats),
            "beats_new": len(new_beats),
            "clusters_old": old_clusters,
            "clusters_new": new_clusters,
            "clusters_new_selected": new_selected,
            "segments_old": old_seg["segments"],
            "segments_new": new_seg["segments"],
            "orphan_segments_old": old_seg["orphans"],
            "orphan_segments_new": new_seg["orphans"],
            "segment_length_min_old": old_seg["min"],
            "segment_length_median_old": old_seg["median"],
            "segment_length_max_old": old_seg["max"],
            "segment_length_min_new": new_seg["min"],
            "segment_length_median_new": new_seg["median"],
            "segment_length_max_new": new_seg["max"],
            "jumpable_beats_old": old_jumpable,
            "jumpable_beats_new": new_jumpable,
            "jumpable_share_old": old_jumpable / n_aligned if n_aligned else 0.0,
            "jumpable_share_new": new_jumpable / n_aligned if n_aligned else 0.0,
            "total_jump_candidates_old": old_cands,
            "total_jump_candidates_new": new_cands,
            "avg_jump_candidates_old": old_cands / n_aligned if n_aligned else 0.0,
            "avg_jump_candidates_new": new_cands / n_aligned if n_aligned else 0.0,
            "aligned_beats": n_aligned,
            "aligned_start_exact_lt_1ms": sum(1 for d in start_diffs if d < 0.001),
            "aligned_start_max_diff_s": max(start_diffs) if start_diffs else 0.0,
            "cluster_ari_aligned": ari,
            "elapsed_s_new": elapsed,
        }
        new_songs.append(
            {
                "song_id": sid,
                "title": song["title"],
                "duration": stats["duration_s_old"],
                "tempo": stats["tempo_bpm_old"],
                "stats": stats,
            }
        )

    ss = [s["stats"] for s in new_songs]
    total_clusters_old = sum(s["clusters_old"] for s in ss)
    total_clusters_new = sum(s["clusters_new"] for s in ss)
    total_segments_old = sum(s["segments_old"] for s in ss)
    total_segments_new = sum(s["segments_new"] for s in ss)
    total_cands_old = sum(s["total_jump_candidates_old"] for s in ss)
    total_cands_new = sum(s["total_jump_candidates_new"] for s in ss)
    paired = sum(s["aligned_beats"] for s in ss)
    total_elapsed = sum(s["elapsed_s_new"] for s in ss)
    aris = [s["cluster_ari_aligned"] for s in ss]

    aggregate = {
        "songs_analyzed": len(ss),
        "songs_failed": 0,
        "total_beats_old": sum(s["beats_old"] for s in ss),
        "total_beats_new": sum(s["beats_new"] for s in ss),
        "paired_aligned_beats": paired,
        "aligned_start_exact_lt_1ms": sum(
            s["aligned_start_exact_lt_1ms"] for s in ss
        ),
        "aligned_start_max_diff_s": max(
            s["aligned_start_max_diff_s"] for s in ss
        ),
        "mean_clusters_old": statistics.mean(s["clusters_old"] for s in ss),
        "mean_clusters_new": statistics.mean(s["clusters_new"] for s in ss),
        "median_clusters_old": statistics.median(s["clusters_old"] for s in ss),
        "median_clusters_new": statistics.median(s["clusters_new"] for s in ss),
        "total_clusters_old": total_clusters_old,
        "total_clusters_new": total_clusters_new,
        "total_segments_old": total_segments_old,
        "total_segments_new": total_segments_new,
        "total_orphan_segments_old": sum(
            s["orphan_segments_old"] for s in ss
        ),
        "total_orphan_segments_new": sum(
            s["orphan_segments_new"] for s in ss
        ),
        "jumpable_beats_old": sum(s["jumpable_beats_old"] for s in ss),
        "jumpable_beats_new": sum(s["jumpable_beats_new"] for s in ss),
        "jumpable_share_old": (
            sum(s["jumpable_beats_old"] for s in ss) / paired if paired else 0.0
        ),
        "jumpable_share_new": (
            sum(s["jumpable_beats_new"] for s in ss) / paired if paired else 0.0
        ),
        "total_jump_candidates_old": total_cands_old,
        "total_jump_candidates_new": total_cands_new,
        "avg_jump_candidates_old": total_cands_old / paired if paired else 0.0,
        "avg_jump_candidates_new": total_cands_new / paired if paired else 0.0,
        "mean_cluster_ari_aligned": statistics.mean(aris),
        "median_cluster_ari_aligned": statistics.median(aris),
        "min_cluster_ari_aligned": min(aris),
        "max_cluster_ari_aligned": max(aris),
        "mean_new_elapsed_s": total_elapsed / len(ss) if ss else 0.0,
        "total_new_elapsed_s": total_elapsed,
        "cluster_count_change_pct": (
            (total_clusters_new - total_clusters_old) / total_clusters_old * 100
            if total_clusters_old
            else 0.0
        ),
        "segment_count_change_pct": (
            (total_segments_new - total_segments_old) / total_segments_old * 100
            if total_segments_old
            else 0.0
        ),
        "jump_candidate_count_change_pct": (
            (total_cands_new - total_cands_old) / total_cands_old * 100
            if total_cands_old
            else 0.0
        ),
    }

    method = dict(meta["method"])
    method["after"] = (
        "New worker InfiniteJukebox (fixed clustering; v2 fixed: restored v1 "
        "n_clusters * silhouette * ratio scoring with no ratio cap) run "
        "locally on the same downloaded source MP3s with default settings"
    )
    # Refresh cluster_metric note from the recomputed data.
    mismatched = [
        s["title"]
        for s in ss
        if s["clusters_new"] != s["clusters_new_selected"]
    ]
    method["cluster_metric"] = (
        "Distinct cluster labels in the retained output beats "
        f"(new selected cluster count matches retained output for "
        f"{len(ss) - len(mismatched)}/{len(ss)} Songs"
        + (
            f"; differs for: {', '.join(mismatched)}"
            if mismatched
            else ""
        )
        + ")."
    )

    new_meta = {
        "generatedAt": datetime.now(timezone.utc).strftime(
            "%Y-%m-%dT%H:%M:%S.%fZ"
        ),
        "method": method,
        "aggregate": aggregate,
        "songs": new_songs,
    }
    with open(meta_path, "w") as f:
        json.dump(new_meta, f, indent=2, ensure_ascii=False)
        f.write("\n")
    print("meta.json updated", flush=True)
    print(json.dumps(aggregate, indent=2)[:1200], flush=True)


if __name__ == "__main__":
    main()
