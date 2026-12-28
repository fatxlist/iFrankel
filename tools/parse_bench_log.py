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

DISPLAY_RE = re.compile(
    r"the display: (\d+) frames to the app in ([0-9.]+) s "
    r"\((\d+) presents asked, (\d+) released, (\d+) dropped, "
    r"(\d+) waits for release, (\d+) held\)"
)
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
IKERNEL_REFRESH_RE = re.compile(
    r"(?:live )?refresh[^\n]*?([0-9]+(?:\.[0-9]+)?)\s*Hz", re.IGNORECASE
)
FRAME_PACE_RE = re.compile(r"frame\s*pace", re.IGNORECASE)

CORE_DEGRAD_KEYS = (
    "rt-translations",
    "rt-translations-loaded",
    "rt-pipelines-created",
    "rt-textures-most",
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
        "dropped": 0,
        "waits_for_release": 0,
        "max_held": 0,
        "display_windows_all": 0,
        "stp_values": [],
        "stp_longest_max": 0.0,
        "stp_windows_all": 0,
        "timeouts": 0,
        "guest_work_samples": 0,
        "guest_work_bounds": 0,
        "guest_work_errors": 0,
        "guest_work_mean_us_vals": [],
        "refresh_switches": [],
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
                result["fps_values"].append(frames / secs)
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

    result["fps"] = summarize(result["fps_values"])
    result["stp"] = summarize(result["stp_values"])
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
        "refresh_switches": [],
        "frame_pace_lines": [],
    }
    if err is not None:
        return result
    if not text.strip():
        result["empty"] = True
        return result

    last_hz = None
    for line in text.splitlines():
        if m := DISPLAY_PATH_RE.search(line):
            desc = m[1].strip()
            result["display_paths"].append(desc)
            if fm := FALLBACKS_RE.search(desc):
                fb = int(fm[1])
                if fb > result["max_fallbacks"]:
                    result["max_fallbacks"] = fb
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


def format_single_report(gpu, ikernel=None):
    lines = [f"gpu-host: {gpu['path']}"]
    if gpu["error"]:
        lines.append(f"  {gpu['error']}")
    elif gpu["empty"]:
        lines.append("  empty log (no data)")
    else:
        fps = gpu.get("fps")
        if fps:
            lines.append(
                f"  FPS (N>=10): count={fps['count']} med={fps['median']:.1f} "
                f"p5={fps['p5']:.1f} p95={fps['p95']:.1f} max={fps['max']:.1f}"
            )
        else:
            lines.append(
                f"  FPS (N>=10): no qualifying windows (total display lines: {gpu['display_windows_all']})"
            )
        lines.append(
            f"  Display totals: dropped={gpu['dropped']} "
            f"waits_for_release={gpu['waits_for_release']} max_held={gpu['max_held']}"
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
        if stp:
            lines.append(
                f"  swap-to-pic ms (N>=10): count={stp['count']} med={stp['median']:.1f} "
                f"p95={stp['p95']:.1f} max={stp['max']:.1f} "
                f"(max longest={gpu['stp_longest_max']:.1f})"
            )
        else:
            lines.append(
                f"  swap-to-pic ms (N>=10): no qualifying windows (total hint lines: {gpu['stp_windows_all']})"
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
                for fp in ikernel["frame_pace_lines"][-3:]:
                    lines.append(f"    {fp}")
            else:
                lines.append("  FramePace lines: none")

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

    b_fps = base.get("fps") or {}
    c_fps = cand.get("fps") or {}
    b_stp = base.get("stp") or {}
    c_stp = cand.get("stp") or {}

    rows = [
        ("FPS median", b_fps.get("median"), c_fps.get("median"), 1),
        ("FPS p5", b_fps.get("p5"), c_fps.get("p5"), 1),
        ("FPS p95", b_fps.get("p95"), c_fps.get("p95"), 1),
        ("FPS max", b_fps.get("max"), c_fps.get("max"), 1),
        ("dropped", base["dropped"], cand["dropped"], 0),
        ("waits_for_release", base["waits_for_release"], cand["waits_for_release"], 0),
        ("max_held", base["max_held"], cand["max_held"], 0),
        ("swap-to-pic med ms", b_stp.get("median"), c_stp.get("median"), 1),
        ("swap-to-pic p95 ms", b_stp.get("p95"), c_stp.get("p95"), 1),
        ("swap-to-pic max ms", b_stp.get("max"), c_stp.get("max"), 1),
        ("timeouts", base["timeouts"], cand["timeouts"], 0),
        (
            "rt-translations",
            base["degradation"].get("rt-translations"),
            cand["degradation"].get("rt-translations"),
            0,
        ),
        (
            "rt-pipelines-created",
            base["degradation"].get("rt-pipelines-created"),
            cand["degradation"].get("rt-pipelines-created"),
            0,
        ),
        (
            "rt-textures-most",
            base["degradation"].get("rt-textures-most"),
            cand["degradation"].get("rt-textures-most"),
            0,
        ),
    ]

    header = f"  {'metric':<22} {'base':>10} {'cand':>10} {'delta':>10}"
    lines.append("")
    lines.append(header)
    lines.append("  " + "-" * (len(header) - 2))
    for name, b_val, c_val, digits in rows:
        b_str = _fmt_num(b_val, digits)
        c_str = _fmt_num(c_val, digits)
        d_str = _fmt_pct_delta(b_val, c_val)
        lines.append(f"  {name:<22} {b_str:>10} {c_str:>10} {d_str:>10}")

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
    parser.add_argument(
        "--compare",
        nargs=2,
        metavar=("BASE_GPU_LOG", "CAND_GPU_LOG"),
        help="Compare two gpu-host.log files side by side",
    )
    args = parser.parse_args(argv)

    if args.compare:
        if args.log or args.ikernel:
            parser.error("--compare cannot be combined with positional log or --ikernel")
        base = parse_gpu_log(args.compare[0])
        cand = parse_gpu_log(args.compare[1])
        print(format_compare_report(base, cand))
        return 0

    if not args.log:
        parser.error("provide <gpu-host.log> or --compare <base_gpu.log> <cand_gpu.log>")

    gpu = parse_gpu_log(args.log)
    ikernel = parse_ikernel_log(args.ikernel) if args.ikernel else None
    print(format_single_report(gpu, ikernel))
    return 0


if __name__ == "__main__":
    sys.exit(main())
