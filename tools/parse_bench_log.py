#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Parse and compare iFrankel benchmark logs (gpu-host.log and optional ikernel.log).

Usage:
  tools/parse_bench_log.py <gpu-host.log> [--ikernel <ikernel.log>]
  tools/parse_bench_log.py --compare <base_gpu.log> <cand_gpu.log>
"""

import argparse
from pathlib import Path
import re
import statistics
import sys

PRESENT_DIR = Path(__file__).resolve().parents[1] / "gpu" / "perf"
if str(PRESENT_DIR) not in sys.path:
    sys.path.insert(0, str(PRESENT_DIR))
import present as sf_present  # noqa: E402

DISPLAY_RE = re.compile(
    r"the display: (\d+) frames to the app in ([0-9.]+) s "
    r"\((\d+) presents asked, (\d+) released, (\d+) dropped, "
    r"(\d+) waits for release, (\d+) held\)"
)
AHB_PEAK_RE = re.compile(r"the display:.*,\s*ahb_peak\s+(\d+)")
PRESENTATION_BACKEND_RE = re.compile(
    r"the display: active presentation backend:\s*(\S+)"
)
DISPLAY_LINK_SKIP_RE = re.compile(
    r"display link: skipped (\d+) \(late (\d+), superseded (\d+)\), "
    r"unlatched (\d+) in ([0-9.]+) s"
)
AHB_WAITS_RE = re.compile(
    r"AHB waits in ([0-9.]+) s: acquire=(\d+) \(retries=(\d+), max=([0-9.]+) ms\), "
    r"wait_for_fences=(\d+) \(max=([0-9.]+) ms\), release_poll=(\d+) \(max=([0-9.]+) ms\)"
)
M2V_PIPE_RE = re.compile(r"\bm2v-pipe:\s*(.*)")
M2V_HIT_RE = re.compile(r"\bhit=(\d+)")
M2V_DUR_RE = re.compile(r"\bdur_ms=([0-9.]+)")
PRECOMPILE_CLUE_RE = re.compile(r"\bprecompile\b", re.IGNORECASE)
LIVE_REFRESH_RE = re.compile(
    r"the display: live refresh ([0-9.]+) Hz \((\d+) ns\)"
    r"( deferred while idle \(keeping ([0-9.]+) Hz\))?"
)
STP_RE = re.compile(
    r"the frame hint: (\d+) frames in ([0-9.]+) s took ([0-9.]+) ms from swap to picture "
    r"at the median \(longest ([0-9.]+)\) against ([0-9.]+) ms; (\d+) threads"
)
TIMEOUT_RE = re.compile(
    r"the frame hint: (\d+) presents timed out waiting for the window's draw in ([0-9.]+) s"
)
GUEST_WORK_RE = re.compile(
    r"guest work: (\d+) samples, (\d+) above copy, (\d+) us mean CPU, (\d+) errors"
)
DEGRAD_PAIR_RE = re.compile(r"\b([a-z][a-z0-9-]*)\s+(\d+)(?=,|$|\s)")

DISPLAY_PATH_RE = re.compile(r"display path: (.+?)\s*$")
FALLBACKS_RE = re.compile(r"fallbacks=(\d+)")
HID_DROP_RE = re.compile(
    r"hid: queue full, dropped event \(size=(\d+), total_drops=(\d+)\)"
)
HID_DROP_NEW_RE = re.compile(
    r"hid: queue full, dropped (\w+) \(size=(\d+), total=(\d+), "
    r"down=(\d+), move=(\d+), up=(\d+), cancel=(\d+)\)"
)
IKERNEL_REFRESH_RE = re.compile(
    r"(?:live )?refresh[^\n]*?([0-9]+(?:\.[0-9]+)?)\s*Hz", re.IGNORECASE
)
FRAME_PACE_RE = re.compile(r"frame\s*pace", re.IGNORECASE)
FRAME_PACE_KEPT_RE = re.compile(r"kept (\d+) refreshes later")
FRAME_PACE_SUMMARY_RE = re.compile(
    r"frame pace summary: swaps=(\d+) later=\[(\d+),(\d+),(\d+),(\d+)\] "
    r"max_later=(\d+) budget_us=(\d+)"
)
CAMERA_PREVIEW_RE = re.compile(
    r"preview (\d+x\d+): ([0-9.]+) fps, overwrites=(\d+), write=([0-9.]+) ms"
)
ENCODER_SUMMARY_RE = re.compile(
    r"encoded (\d+) frames \(([0-9]+)s avgFps=([0-9.]+) avgKbps=(\d+) idr=(\d+)\)"
)

CORE_DEGRAD_KEYS = (
    "rt-translations",
    "rt-translations-loaded",
    "rt-pipelines-created",
    "rt-pipeline-cache-hits",
    "rt-pipeline-cache-misses",
    "rt-creations-before-seed",
    "rt-first-use-waits",
    "rt-textures-most",
    "rt-texture-block-sparse-blocks-most",
    "rt-texture-block-sparse-bytes-most",
    "rt-cache-lookup-ns",
    "rt-render-content-make-ns",
    "rt-surface-pages-answer-ns",
    "rt-fills-cache-view-cpu-ns",
    "rt-downloads-cache-view-cpu-ns",
    "rt-commit-to-scheduled-ns",
    "rt-inline-discards",
    "rt-inline-discard-rej-vertex",
    "rt-inline-discard-rej-pass",
)
MEM_KEY_RE = re.compile(r"(live|held|pool-bytes|memory|bytes-most)")


def percentile(values, pct):
    if not values:
        return None
    s = sorted(values)
    idx = (len(s) - 1) * (pct / 100.0)
    lo = int(idx)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (idx - lo)


def summarize(values):
    if not values:
        return None
    return {
        "count": len(values),
        "median": statistics.median(values),
        "p5": percentile(values, 5),
        "p95": percentile(values, 95),
        "max": max(values),
    }


def _read_text(path):
    p = Path(path)
    if not p.is_file():
        return None, f"missing file: {p}"
    text = p.read_text(errors="replace")
    return text, None


def parse_gpu_log(path, min_frames=10):
    text, err = _read_text(path)
    result = {
        "path": str(path),
        "error": err,
        "empty": False,
        "fps_values": [],
        "fps_active_values": [],
        "dropped": 0,
        "waits_for_release": 0,
        "max_held": 0,
        "display_windows_all": 0,
        "low_frame_windows": 0,
        "stp_values": [],
        "stp_longest_max": 0.0,
        "stp_longest_all_max": 0.0,
        "stp_windows_all": 0,
        "timeouts": 0,
        "guest_work_samples": 0,
        "guest_work_bounds": 0,
        "guest_work_errors": 0,
        "guest_work_mean_us_vals": [],
        "refresh_switches": [],
        "presentation_backends": [],
        "ahb_peak": None,
        "display_link": {
            "windows": 0,
            "skipped": 0,
            "late": 0,
            "superseded": 0,
            "unlatched": 0,
            "secs": 0.0,
        },
        "ahb_waits": {
            "windows": 0,
            "secs": 0.0,
            "acquire": 0,
            "acquire_retries": 0,
            "acquire_max_ms": 0.0,
            "wait_for_fences": 0,
            "wait_for_fences_max_ms": 0.0,
            "release_poll": 0,
            "release_poll_max_ms": 0.0,
        },
        "m2v_pipe": {
            "count": 0,
            "misses": 0,
            "max_dur_ms": None,
        },
        "precompile_seen": False,
        "degradation": {},
    }
    if err is not None:
        return result
    if not text.strip():
        result["empty"] = True
        return result

    for line in text.splitlines():
        if m := DISPLAY_RE.search(line):
            frames = int(m[1])
            secs = float(m[2])
            dropped = int(m[5])
            waits = int(m[6])
            held = int(m[7])
            result["display_windows_all"] += 1
            result["dropped"] += dropped
            result["waits_for_release"] += waits
            if held > result["max_held"]:
                result["max_held"] = held
            if frames >= min_frames and secs > 0:
                fps_val = frames / secs
                result["fps_values"].append(fps_val)
                if frames >= 30:
                    result["fps_active_values"].append(fps_val)
            elif frames > 0:
                result["low_frame_windows"] += 1
        elif m := PRESENTATION_BACKEND_RE.search(line):
            backend = m[1]
            if backend not in result["presentation_backends"]:
                result["presentation_backends"].append(backend)
        elif m := DISPLAY_LINK_SKIP_RE.search(line):
            dl = result["display_link"]
            dl["windows"] += 1
            dl["skipped"] += int(m[1])
            dl["late"] += int(m[2])
            dl["superseded"] += int(m[3])
            dl["unlatched"] += int(m[4])
            dl["secs"] += float(m[5])
        elif m := AHB_WAITS_RE.search(line):
            aw = result["ahb_waits"]
            aw["windows"] += 1
            aw["secs"] += float(m[1])
            aw["acquire"] += int(m[2])
            aw["acquire_retries"] += int(m[3])
            aw["acquire_max_ms"] = max(aw["acquire_max_ms"], float(m[4]))
            aw["wait_for_fences"] += int(m[5])
            aw["wait_for_fences_max_ms"] = max(aw["wait_for_fences_max_ms"], float(m[6]))
            aw["release_poll"] += int(m[7])
            aw["release_poll_max_ms"] = max(aw["release_poll_max_ms"], float(m[8]))
        elif m := M2V_PIPE_RE.search(line):
            body = m[1]
            mp = result["m2v_pipe"]
            mp["count"] += 1
            if hm := M2V_HIT_RE.search(body):
                if int(hm[1]) == 0:
                    mp["misses"] += 1
            if dm := M2V_DUR_RE.search(body):
                dur = float(dm[1])
                if mp["max_dur_ms"] is None or dur > mp["max_dur_ms"]:
                    mp["max_dur_ms"] = dur
        elif m := LIVE_REFRESH_RE.search(line):
            hz = float(m[1])
            deferred = bool(m[3])
            kept = float(m[4]) if m[4] else None
            result["refresh_switches"].append(
                {"hz": hz, "deferred": deferred, "kept_hz": kept}
            )
        elif m := STP_RE.search(line):
            frames = int(m[1])
            med_ms = float(m[3])
            longest_ms = float(m[4])
            result["stp_windows_all"] += 1
            if longest_ms > result["stp_longest_all_max"]:
                result["stp_longest_all_max"] = longest_ms
            if frames >= min_frames:
                result["stp_values"].append(med_ms)
                if longest_ms > result["stp_longest_max"]:
                    result["stp_longest_max"] = longest_ms
        elif m := TIMEOUT_RE.search(line):
            result["timeouts"] += int(m[1])
        elif m := GUEST_WORK_RE.search(line):
            samples = int(m[1])
            result["guest_work_samples"] += samples
            result["guest_work_bounds"] += int(m[2])
            if samples > 0:
                result["guest_work_mean_us_vals"].append(float(m[3]))
            result["guest_work_errors"] += int(m[4])
        elif "degradation counts:" in line:
            body = line.split("degradation counts:", 1)[1]
            snap = {k: int(v) for k, v in DEGRAD_PAIR_RE.findall(body)}
            if snap:
                result["degradation"] = snap

        if m := AHB_PEAK_RE.search(line):
            peak = int(m[1])
            if result["ahb_peak"] is None or peak > result["ahb_peak"]:
                result["ahb_peak"] = peak
        if PRECOMPILE_CLUE_RE.search(line):
            result["precompile_seen"] = True

    result["fps"] = summarize(result["fps_values"])
    result["fps_active"] = summarize(result["fps_active_values"])
    result["stp"] = summarize(result["stp_values"])
    result["pipeline_cache_hit_rate"] = pipeline_cache_hit_rate(result["degradation"])
    result["cache_mode"] = classify_cache_mode(
        result["degradation"], precompile_seen=result["precompile_seen"]
    )
    return result


def parse_ikernel_log(path):
    text, err = _read_text(path)
    result = {
        "path": str(path),
        "error": err,
        "empty": False,
        "display_paths": [],
        "max_fallbacks": 0,
        "hid_drop_lines": 0,
        "hid_total_drops": 0,
        "hid_phase_seen": False,
        "hid_phase_drops": {"down": 0, "move": 0, "up": 0, "cancel": 0},
        "refresh_switches": [],
        "frame_pace_lines": [],
        "frame_pace_later": [0, 0, 0, 0],
        "frame_pace_max_later": None,
        "frame_pace_has_summary": False,
    }
    if err is not None:
        return result
    if not text.strip():
        result["empty"] = True
        return result

    last_hz = None
    per_swap_later = [0, 0, 0, 0]
    per_swap_max_later = None
    for line in text.splitlines():
        if m := DISPLAY_PATH_RE.search(line):
            desc = m[1].strip()
            result["display_paths"].append(desc)
            if fm := FALLBACKS_RE.search(desc):
                fb = int(fm[1])
                if fb > result["max_fallbacks"]:
                    result["max_fallbacks"] = fb
        elif m := HID_DROP_NEW_RE.search(line):
            result["hid_drop_lines"] += 1
            result["hid_phase_seen"] = True
            total = int(m[3])
            if total > result["hid_total_drops"]:
                result["hid_total_drops"] = total
            for phase, val in (
                ("down", int(m[4])),
                ("move", int(m[5])),
                ("up", int(m[6])),
                ("cancel", int(m[7])),
            ):
                if val > result["hid_phase_drops"][phase]:
                    result["hid_phase_drops"][phase] = val
        elif m := HID_DROP_RE.search(line):
            result["hid_drop_lines"] += 1
            total = int(m[2])
            if total > result["hid_total_drops"]:
                result["hid_total_drops"] = total
        elif m := IKERNEL_REFRESH_RE.search(line):
            hz = float(m[1])
            if hz != last_hz:
                result["refresh_switches"].append(hz)
                last_hz = hz
        if FRAME_PACE_RE.search(line):
            result["frame_pace_lines"].append(line.strip())
            if sm := FRAME_PACE_SUMMARY_RE.search(line):
                result["frame_pace_has_summary"] = True
                for i in range(4):
                    result["frame_pace_later"][i] += int(sm[i + 2])
                mx = int(sm[6])
                if result["frame_pace_max_later"] is None or mx > result["frame_pace_max_later"]:
                    result["frame_pace_max_later"] = mx
            elif km := FRAME_PACE_KEPT_RE.search(line):
                kept = int(km[1])
                per_swap_later[kept if kept < 3 else 3] += 1
                if per_swap_max_later is None or kept > per_swap_max_later:
                    per_swap_max_later = kept

    if not result["frame_pace_has_summary"] and per_swap_max_later is not None:
        result["frame_pace_later"] = per_swap_later
        result["frame_pace_max_later"] = per_swap_max_later

    return result


def parse_logcat_log(path):
    text, err = _read_text(path)
    result = {
        "path": str(path),
        "error": err,
        "empty": False,
        "display_link": {
            "windows": 0,
            "skipped": 0,
            "late": 0,
            "superseded": 0,
            "unlatched": 0,
            "secs": 0.0,
        },
        "camera_preview": [],
        "encoder_sessions": [],
    }
    if err is not None:
        return result
    if not text.strip():
        result["empty"] = True
        return result

    for line in text.splitlines():
        if m := DISPLAY_LINK_SKIP_RE.search(line):
            dl = result["display_link"]
            dl["windows"] += 1
            dl["skipped"] += int(m[1])
            dl["late"] += int(m[2])
            dl["superseded"] += int(m[3])
            dl["unlatched"] += int(m[4])
            dl["secs"] += float(m[5])
        elif m := CAMERA_PREVIEW_RE.search(line):
            result["camera_preview"].append(
                {
                    "size": m[1],
                    "fps": float(m[2]),
                    "overwrites": int(m[3]),
                    "write_ms": float(m[4]),
                }
            )
        elif m := ENCODER_SUMMARY_RE.search(line):
            result["encoder_sessions"].append(
                {
                    "frames": int(m[1]),
                    "secs": int(m[2]),
                    "avg_fps": float(m[3]),
                    "avg_kbps": int(m[4]),
                    "idr": int(m[5]),
                }
            )
    return result


def parse_sf_latency(path):
    text, err = _read_text(path)
    result = {
        "path": str(path),
        "error": err,
        "empty": False,
        "period_ns": None,
        "frames": 0,
        "span_s": 0.0,
        "fps": None,
        "gap_med_ms": None,
        "gap_p95_ms": None,
        "gap_p99_ms": None,
        "gap_max_ms": None,
        "over_2x": 0,
        "over_33ms": 0,
        "approx": False,
        "periods_ns": [],
    }
    if err is not None:
        return result
    if not text.strip():
        result["empty"] = True
        return result
    try:
        period, times = sf_present.frames(text.splitlines())
        result["periods_ns"] = [period]
    except ValueError as exc:
        msg = str(exc)
        if "display period changed" not in msg and "non-overlapping windows" not in msg:
            result["error"] = f"invalid latency data: {exc}"
            return result
        periods = []
        shown = set()
        for line in text.splitlines():
            parts = line.split()
            if len(parts) == 1:
                try:
                    val = int(parts[0])
                except ValueError:
                    continue
                if 0 < val <= sf_present.MAX_INT64 and val not in periods:
                    periods.append(val)
            elif len(parts) == 3:
                try:
                    vals = [int(x) for x in parts]
                except ValueError:
                    continue
                if all(0 < t < sf_present.MAX_INT64 for t in vals):
                    shown.add(vals[1])
        times = sorted(shown)
        if not periods or len(times) < 2:
            result["error"] = f"invalid latency data: {exc}"
            return result
        period = min(periods)
        result["approx"] = True
        result["periods_ns"] = periods
        result["note"] = msg
    gaps = [b - a for a, b in zip(times, times[1:])]
    span_s = (times[-1] - times[0]) / 1e9 if len(times) >= 2 else 0.0
    result["period_ns"] = period
    result["frames"] = len(times)
    result["span_s"] = span_s
    result["fps"] = (len(gaps) / span_s) if span_s > 0 else None
    result["gap_med_ms"] = statistics.median(gaps) / 1e6
    result["gap_p95_ms"] = percentile(gaps, 95) / 1e6
    result["gap_p99_ms"] = percentile(gaps, 99) / 1e6
    result["gap_max_ms"] = max(gaps) / 1e6
    result["over_2x"] = sum(1 for g in gaps if g > 2 * period)
    result["over_33ms"] = sum(1 for g in gaps if g > 33_000_000)
    return result


def select_degrad_highlights(degrad):
    """Return ordered list of (key, value) highlights from a degradation snapshot."""
    if not degrad:
        return []
    seen = set()
    items = []

    def add(key):
        if key in degrad and key not in seen:
            seen.add(key)
            items.append((key, degrad[key]))

    for key in CORE_DEGRAD_KEYS:
        add(key)
    for key in sorted(degrad):
        if MEM_KEY_RE.search(key):
            add(key)
    for key in sorted(degrad):
        if key.startswith("rt-refused-") or "refused" in key:
            add(key)
    for key in sorted(degrad):
        if "fallback" in key:
            add(key)
    return items


def pipeline_cache_hit_rate(degrad):
    """Return pipeline cache hit rate percentage (0.0-100.0), or None if no lookups."""
    hits = degrad.get("rt-pipeline-cache-hits")
    misses = degrad.get("rt-pipeline-cache-misses")
    if hits is None and misses is None:
        return None
    total = (hits or 0) + (misses or 0)
    if total == 0:
        return None
    return (hits or 0) / total * 100.0


def classify_cache_mode(degrad, precompile_seen=False):
    """Classify shader/pipeline cache warmth from degradation counts and precompile clues.

    Returns one of "COLD", "HALF_WARM_REPLAY", "TRUE_WARM", or None when no cache keys exist.
    Heuristic:
      - COLD: no disk translations loaded (`rt-translations-loaded` == 0), no precompile clue,
        and either zero pipeline cache hits with activity (translations >= 50, misses > 0,
        pipelines created >= 50, or creations-before-seed > 0), or translations >= 50 with
        pipeline cache hit rate < 5%.
      - TRUE_WARM: pipeline cache hit rate >= 80%, `rt-creations-before-seed` == 0, and
        translations are either mostly loaded (>= 80% when `rt-translations-loaded` is reported)
        or small (< 50 otherwise).
      - HALF_WARM_REPLAY: partial warmth (disk translations loaded or precompile clue present,
        pipeline cache hit rate < 80%, or creations happened before seed).
    """
    cache_keys = (
        "rt-translations",
        "rt-translations-loaded",
        "rt-pipeline-cache-hits",
        "rt-pipeline-cache-misses",
        "rt-creations-before-seed",
    )
    if not any(k in degrad for k in cache_keys) and not precompile_seen:
        return None

    translations = degrad.get("rt-translations", 0)
    loaded = degrad.get("rt-translations-loaded", 0)
    created = degrad.get("rt-pipelines-created", 0)
    hits = degrad.get("rt-pipeline-cache-hits", 0)
    misses = degrad.get("rt-pipeline-cache-misses", 0)
    before_seed = degrad.get("rt-creations-before-seed", 0)
    hit_rate = pipeline_cache_hit_rate(degrad)

    if not any((translations, loaded, created, hits, misses, before_seed)) and not precompile_seen:
        return None

    if not precompile_seen and loaded == 0:
        if hits == 0 and (
            translations >= 50 or misses > 0 or created >= 50 or before_seed > 0
        ):
            return "COLD"
        if translations >= 50 and hit_rate is not None and hit_rate < 5.0:
            return "COLD"

    translations_warm = (
        loaded >= translations * 0.8
        if "rt-translations-loaded" in degrad
        else translations < 50
    )
    if hit_rate is not None and hit_rate >= 80.0 and before_seed == 0 and translations_warm:
        return "TRUE_WARM"

    return "HALF_WARM_REPLAY"


def check_cold_cache(base_degrad, cand_degrad):
    """Return warning text if rt-translations differs significantly between runs."""
    b = base_degrad.get("rt-translations")
    c = cand_degrad.get("rt-translations")
    if b is None and c is None:
        return None
    b = 0 if b is None else b
    c = 0 if c is None else c
    diff = abs(c - b)
    hi = max(b, c)
    if hi == 0:
        return None
    if (min(b, c) == 0 and hi >= 50) or diff >= 200 or (diff >= 50 and diff / hi > 0.10):
        return (
            f"WARNING: possible cold shader cache skew: "
            f"rt-translations base={b} vs cand={c} (delta={c - b:+d})"
        )
    return None


def _fmt_num(val, digits=1):
    return "n/a" if val is None else f"{val:.{digits}f}"


def _fmt_pct_delta(base_val, cand_val):
    if base_val is None or cand_val is None:
        return "n/a"
    if base_val == 0:
        return "n/a" if cand_val == 0 else "+inf%"
    pct = (cand_val - base_val) / base_val * 100.0
    return f"{pct:+.1f}%"


def format_single_report(gpu, ikernel=None, logcat=None, sf=None):
    lines = [f"gpu-host: {gpu['path']}"]
    if gpu["error"]:
        lines.append(f"  {gpu['error']}")
    elif gpu["empty"]:
        lines.append("  empty log (no data)")
    else:
        fps = gpu.get("fps")
        low_note = (
            f" (low-frame windows<10: {gpu['low_frame_windows']})"
            if gpu.get("low_frame_windows", 0) > 0
            else ""
        )
        if fps:
            lines.append(
                f"  FPS (N>=10): count={fps['count']} med={fps['median']:.1f} "
                f"p5={fps['p5']:.1f} p95={fps['p95']:.1f} max={fps['max']:.1f}{low_note}"
            )
        else:
            lines.append(
                f"  FPS (N>=10): no qualifying windows (total display lines: {gpu['display_windows_all']}){low_note}"
            )
        fps_act = gpu.get("fps_active")
        if fps_act:
            lines.append(
                f"  FPS active (N>=30): count={fps_act['count']} med={fps_act['median']:.1f} "
                f"p5={fps_act['p5']:.1f} p95={fps_act['p95']:.1f} max={fps_act['max']:.1f}"
            )
        lines.append(
            f"  Display totals: dropped={gpu['dropped']} "
            f"waits_for_release={gpu['waits_for_release']} max_held={gpu['max_held']}"
        )
        if gpu["presentation_backends"]:
            lines.append(
                f"  Presentation backend: {' -> '.join(gpu['presentation_backends'])}"
            )
        if gpu["ahb_peak"] is not None:
            lines.append(f"  AHB peak: {gpu['ahb_peak']}")
        dl = gpu["display_link"]
        if dl["windows"]:
            lines.append(
                f"  Display link: skipped={dl['skipped']} "
                f"(late={dl['late']}, superseded={dl['superseded']}) "
                f"unlatched={dl['unlatched']} in {dl['secs']:.2f} s"
            )
        aw = gpu["ahb_waits"]
        if aw["windows"]:
            lines.append(
                f"  AHB waits ({aw['secs']:.2f} s): acquire={aw['acquire']} "
                f"(retries={aw['acquire_retries']}, max={aw['acquire_max_ms']:.2f} ms), "
                f"wait_for_fences={aw['wait_for_fences']} "
                f"(max={aw['wait_for_fences_max_ms']:.2f} ms), "
                f"release_poll={aw['release_poll']} "
                f"(max={aw['release_poll_max_ms']:.2f} ms)"
            )
        if gpu["refresh_switches"]:
            sw = ", ".join(
                f"{r['hz']:.1f} Hz (deferred, kept {r['kept_hz']:.1f} Hz)"
                if r["deferred"] and r["kept_hz"] is not None
                else f"{r['hz']:.1f} Hz"
                for r in gpu["refresh_switches"]
            )
            lines.append(f"  Live refresh: {sw}")

        stp = gpu.get("stp")
        all_max_note = (
            f" [all-windows max longest={gpu['stp_longest_all_max']:.1f}]"
            if gpu.get("stp_longest_all_max", 0.0) > gpu.get("stp_longest_max", 0.0)
            else ""
        )
        if stp:
            lines.append(
                f"  swap-to-pic ms (N>=10): count={stp['count']} med={stp['median']:.1f} "
                f"p95={stp['p95']:.1f} max={stp['max']:.1f} "
                f"(max longest={gpu['stp_longest_max']:.1f}){all_max_note}"
            )
        else:
            lines.append(
                f"  swap-to-pic ms (N>=10): no qualifying windows (total hint lines: {gpu['stp_windows_all']}){all_max_note}"
            )
        lines.append(f"  Present timeouts: {gpu['timeouts']}")
        if gpu["guest_work_samples"] or gpu["guest_work_errors"]:
            mean_us = (
                statistics.mean(gpu["guest_work_mean_us_vals"])
                if gpu["guest_work_mean_us_vals"]
                else 0.0
            )
            lines.append(
                f"  Guest work: samples={gpu['guest_work_samples']} "
                f"above_copy={gpu['guest_work_bounds']} mean_cpu_us={mean_us:.0f} "
                f"errors={gpu['guest_work_errors']}"
            )

        mp = gpu["m2v_pipe"]
        if mp["count"]:
            lines.append(
                f"  m2v-pipe: count={mp['count']} misses={mp['misses']} "
                f"max_dur_ms={_fmt_num(mp['max_dur_ms'], 1)}"
            )

        if gpu["cache_mode"]:
            lines.append(f"  Cache mode: {gpu['cache_mode']}")
        hit_rate = gpu.get("pipeline_cache_hit_rate")
        if hit_rate is not None:
            hits = gpu["degradation"].get("rt-pipeline-cache-hits", 0)
            misses = gpu["degradation"].get("rt-pipeline-cache-misses", 0)
            lines.append(
                f"  Pipeline cache hit-rate: {hit_rate:.1f}% ({hits}/{hits + misses})"
            )

        highlights = select_degrad_highlights(gpu["degradation"])
        if highlights:
            lines.append(
                f"  Degradation counts (last snapshot, {len(gpu['degradation'])} keys):"
            )
            for key, val in highlights:
                lines.append(f"    {key}: {val}")
        else:
            lines.append("  Degradation counts: none")

    if ikernel is not None:
        lines.append(f"ikernel: {ikernel['path']}")
        if ikernel["error"]:
            lines.append(f"  {ikernel['error']}")
        elif ikernel["empty"]:
            lines.append("  empty log (no data)")
        else:
            if ikernel["display_paths"]:
                seen_paths = []
                for p in ikernel["display_paths"]:
                    if p not in seen_paths:
                        seen_paths.append(p)
                lines.append(f"  Display path(s): {' -> '.join(seen_paths)}")
                if ikernel["max_fallbacks"]:
                    lines.append(f"  Display fallbacks: {ikernel['max_fallbacks']}")
            else:
                lines.append("  Display path(s): none")
            if ikernel["hid_phase_seen"]:
                pd = ikernel["hid_phase_drops"]
                lines.append(
                    f"  HID queue full: log_lines={ikernel['hid_drop_lines']} "
                    f"total_drops={ikernel['hid_total_drops']} "
                    f"(down={pd['down']}, move={pd['move']}, up={pd['up']}, cancel={pd['cancel']})"
                )
            else:
                lines.append(
                    f"  HID queue full: log_lines={ikernel['hid_drop_lines']} "
                    f"total_drops={ikernel['hid_total_drops']}"
                )
            if ikernel["refresh_switches"]:
                sw = " -> ".join(f"{hz:.1f} Hz" for hz in ikernel["refresh_switches"])
                lines.append(f"  Refresh switches: {sw}")
            else:
                lines.append("  Refresh switches: none")
            if ikernel["frame_pace_lines"]:
                lines.append(f"  FramePace lines: {len(ikernel['frame_pace_lines'])}")
                if ikernel["frame_pace_max_later"] is not None:
                    b = ikernel["frame_pace_later"]
                    lines.append(
                        f"  FramePace later: 0={b[0]} 1={b[1]} 2={b[2]} 3+={b[3]} "
                        f"max={ikernel['frame_pace_max_later']}"
                    )
                for fp in ikernel["frame_pace_lines"][-3:]:
                    lines.append(f"    {fp}")
            else:
                lines.append("  FramePace lines: none")

    if logcat is not None:
        lines.append(f"logcat: {logcat['path']}")
        if logcat["error"]:
            lines.append(f"  {logcat['error']}")
        elif logcat["empty"]:
            lines.append("  empty log (no data)")
        else:
            dl = logcat["display_link"]
            if dl["windows"] and not gpu["display_link"]["windows"]:
                lines.append(
                    f"  Display link: skipped={dl['skipped']} "
                    f"(late={dl['late']}, superseded={dl['superseded']}) "
                    f"unlatched={dl['unlatched']} in {dl['secs']:.2f} s"
                )
            elif dl["windows"]:
                lines.append(
                    f"  Display link (logcat): skipped={dl['skipped']} "
                    f"(late={dl['late']}, superseded={dl['superseded']}) "
                    f"unlatched={dl['unlatched']} in {dl['secs']:.2f} s"
                )
            if logcat["camera_preview"]:
                by_size = {}
                for item in logcat["camera_preview"]:
                    by_size.setdefault(item["size"], []).append(item)
                for size, cp in by_size.items():
                    med_fps = statistics.median(x["fps"] for x in cp)
                    tot_ov = sum(x["overwrites"] for x in cp)
                    med_wr = statistics.median(x["write_ms"] for x in cp)
                    lines.append(
                        f"  Camera preview ({size}, n={len(cp)}): "
                        f"med={med_fps:.1f} fps, overwrites={tot_ov}, med_write={med_wr:.1f} ms"
                    )
            for enc in logcat["encoder_sessions"]:
                lines.append(
                    f"  Camera encoder: frames={enc['frames']} ({enc['secs']}s "
                    f"avgFps={enc['avg_fps']:.1f} avgKbps={enc['avg_kbps']} idr={enc['idr']})"
                )

    if sf is not None:
        lines.append(f"SurfaceFlinger glass: {sf['path']}")
        if sf["error"]:
            lines.append(f"  {sf['error']}")
        elif sf["empty"]:
            lines.append("  empty log (no data)")
        else:
            extra = ""
            if sf.get("approx"):
                ps = ",".join(f"{p / 1e6:.2f}" for p in sf.get("periods_ns", []))
                extra = f" [approx, periods_ms={ps}]"
            lines.append(
                f"  frames={sf['frames']} span={sf['span_s']:.2f} s "
                f"fps={_fmt_num(sf['fps'], 2)} period={sf['period_ns'] / 1e6:.3f} ms{extra}"
            )
            lines.append(
                f"  gaps ms: med={sf['gap_med_ms']:.2f} p95={sf['gap_p95_ms']:.2f} "
                f"p99={sf['gap_p99_ms']:.2f} max={sf['gap_max_ms']:.2f} "
                f"over_2x={sf['over_2x']} over_33ms={sf['over_33ms']}"
            )

    return "\n".join(lines)


def format_compare_report(base, cand):
    lines = [
        f"compare base: {base['path']}",
        f"compare cand: {cand['path']}",
    ]
    for label, entry in (("base", base), ("cand", cand)):
        if entry["error"]:
            lines.append(f"  {label}: {entry['error']}")
        elif entry["empty"]:
            lines.append(f"  {label}: empty log (no data)")

    if base.get("cache_mode") or cand.get("cache_mode"):
        lines.append(
            f"  cache mode: base={base.get('cache_mode') or 'n/a'} "
            f"cand={cand.get('cache_mode') or 'n/a'}"
        )

    b_fps = base.get("fps") or {}
    c_fps = cand.get("fps") or {}
    b_stp = base.get("stp") or {}
    c_stp = cand.get("stp") or {}

    rows = [
        ("FPS median", b_fps.get("median"), c_fps.get("median"), 1, False),
        ("FPS p5", b_fps.get("p5"), c_fps.get("p5"), 1, False),
        ("FPS p95", b_fps.get("p95"), c_fps.get("p95"), 1, False),
        ("FPS max", b_fps.get("max"), c_fps.get("max"), 1, False),
        ("dropped", base["dropped"], cand["dropped"], 0, False),
        ("waits_for_release", base["waits_for_release"], cand["waits_for_release"], 0, False),
        ("max_held", base["max_held"], cand["max_held"], 0, False),
        ("swap-to-pic med ms", b_stp.get("median"), c_stp.get("median"), 1, False),
        ("swap-to-pic p95 ms", b_stp.get("p95"), c_stp.get("p95"), 1, False),
        ("swap-to-pic max ms", b_stp.get("max"), c_stp.get("max"), 1, False),
        ("timeouts", base["timeouts"], cand["timeouts"], 0, False),
        (
            "rt-translations",
            base["degradation"].get("rt-translations"),
            cand["degradation"].get("rt-translations"),
            0,
            False,
        ),
        (
            "rt-pipelines-created",
            base["degradation"].get("rt-pipelines-created"),
            cand["degradation"].get("rt-pipelines-created"),
            0,
            False,
        ),
        (
            "rt-pipeline-cache-hits",
            base["degradation"].get("rt-pipeline-cache-hits"),
            cand["degradation"].get("rt-pipeline-cache-hits"),
            0,
            False,
        ),
        (
            "rt-pipeline-cache-misses",
            base["degradation"].get("rt-pipeline-cache-misses"),
            cand["degradation"].get("rt-pipeline-cache-misses"),
            0,
            False,
        ),
        (
            "pipeline cache hit-rate %",
            base.get("pipeline_cache_hit_rate"),
            cand.get("pipeline_cache_hit_rate"),
            1,
            True,
        ),
        (
            "rt-creations-before-seed",
            base["degradation"].get("rt-creations-before-seed"),
            cand["degradation"].get("rt-creations-before-seed"),
            0,
            False,
        ),
        (
            "rt-first-use-waits",
            base["degradation"].get("rt-first-use-waits"),
            cand["degradation"].get("rt-first-use-waits"),
            0,
            False,
        ),
        (
            "rt-textures-most",
            base["degradation"].get("rt-textures-most"),
            cand["degradation"].get("rt-textures-most"),
            0,
            False,
        ),
        (
            "rt-texture-block-sparse-blocks-most",
            base["degradation"].get("rt-texture-block-sparse-blocks-most"),
            cand["degradation"].get("rt-texture-block-sparse-blocks-most"),
            0,
            False,
        ),
        (
            "rt-texture-block-sparse-bytes-most",
            base["degradation"].get("rt-texture-block-sparse-bytes-most"),
            cand["degradation"].get("rt-texture-block-sparse-bytes-most"),
            0,
            False,
        ),
    ]
    for key in (
        "rt-cache-lookup-ns",
        "rt-render-content-make-ns",
        "rt-surface-pages-answer-ns",
        "rt-fills-cache-view-cpu-ns",
        "rt-downloads-cache-view-cpu-ns",
        "rt-commit-to-scheduled-ns",
        "rt-inline-discards",
        "rt-inline-discard-rej-vertex",
        "rt-inline-discard-rej-pass",
    ):
        if key in base["degradation"] or key in cand["degradation"]:
            rows.append((key, base["degradation"].get(key), cand["degradation"].get(key), 0, False))
    if base.get("ahb_peak") is not None or cand.get("ahb_peak") is not None:
        rows.append(("ahb_peak", base.get("ahb_peak"), cand.get("ahb_peak"), 0, False))
    if base["m2v_pipe"]["count"] or cand["m2v_pipe"]["count"]:
        rows.append(("m2v-pipe count", base["m2v_pipe"]["count"], cand["m2v_pipe"]["count"], 0, False))
        rows.append(("m2v-pipe misses", base["m2v_pipe"]["misses"], cand["m2v_pipe"]["misses"], 0, False))
        rows.append(
            (
                "m2v-pipe max dur ms",
                base["m2v_pipe"]["max_dur_ms"],
                cand["m2v_pipe"]["max_dur_ms"],
                1,
                False,
            )
        )

    header = f"  {'metric':<36} {'base':>10} {'cand':>10} {'delta':>10}"
    lines.append("")
    lines.append(header)
    lines.append("  " + "-" * (len(header) - 2))
    for name, b_val, c_val, digits, is_pp in rows:
        b_str = _fmt_num(b_val, digits)
        c_str = _fmt_num(c_val, digits)
        if is_pp and b_val is not None and c_val is not None:
            d_str = f"{c_val - b_val:+.1f}pp"
        else:
            d_str = _fmt_pct_delta(b_val, c_val)
        lines.append(f"  {name:<36} {b_str:>10} {c_str:>10} {d_str:>10}")

    warn = check_cold_cache(base["degradation"], cand["degradation"])
    if warn:
        lines.append("")
        lines.append(warn)
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Parse and compare iFrankel gpu-host.log / ikernel.log files."
    )
    parser.add_argument("log", nargs="?", help="Path to gpu-host.log")
    parser.add_argument("--ikernel", help="Optional path to ikernel.log")
    parser.add_argument("--logcat", help="Optional path to logcat.log")
    parser.add_argument("--sf", help="Optional path to SurfaceFlinger --latency capture")
    parser.add_argument(
        "--compare",
        nargs=2,
        metavar=("BASE_GPU_LOG", "CAND_GPU_LOG"),
        help="Compare two gpu-host.log files side by side",
    )
    args = parser.parse_args(argv)

    if args.compare:
        if args.log or args.ikernel or args.logcat or args.sf:
            parser.error("--compare cannot be combined with positional log, --ikernel, --logcat, or --sf")
        base = parse_gpu_log(args.compare[0])
        cand = parse_gpu_log(args.compare[1])
        print(format_compare_report(base, cand))
        return 0

    if not args.log:
        parser.error("provide <gpu-host.log> or --compare <base_gpu.log> <cand_gpu.log>")

    gpu = parse_gpu_log(args.log)
    ikernel = parse_ikernel_log(args.ikernel) if args.ikernel else None
    logcat = parse_logcat_log(args.logcat) if args.logcat else None
    sf = parse_sf_latency(args.sf) if args.sf else None
    print(format_single_report(gpu, ikernel, logcat=logcat, sf=sf))
    return 0


if __name__ == "__main__":
    sys.exit(main())
