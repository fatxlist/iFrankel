#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Unified screenshot-verified performance benchmark for iFrankel on Pixel 10.

Reuses tools/panel.py touch/swipe helpers (--swipe-hz 120, monotonic deadlines)
and tools/parse_bench_log.py for log analysis.

Modes:
  --verify-steps --out DIR   Run 1 cycle, capture PNG after every step, check pixel diff
  --run --out DIR            Run loop for --duration s (default 75; --passes => 130 s),
                             pull logs via /data/local/tmp -> Download, run parse_bench_log.py
  --enable-panel-port        Write --panel-port 27042 into files/ikernel.args via run-as
  --dry-run                  Print the calibrated step sequence without touching device
"""

import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import zlib

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import panel  # noqa: E402

APP_PACKAGE = "dev.idroid.panel"
DEFAULT_DOWNLOAD_DIR = Path("/storage/emulated/0/Download")
DEFAULT_SWIPE_HZ = 120.0
DEFAULT_DURATION_S = 75.0
CAMERA_DURATION_S = 25.0
PASSES_DURATION_S = 130.0
DEFAULT_MIN_DIFF_PCT = 1.5
TMP_SHOT_PATH = "/data/local/tmp/idroid-bench-shot.png"
PROFILES = ("full", "active", "camera")

# Normalized (0..1) gesture layout calibrated for Pixel 10 iOS 27.2.1 Home Screen (1080x2424).
# Override any field via --layout path/to/layout.json.
DEFAULT_LAYOUT = {
    "home_pages": 1,
    "settings_icon": [0.857, 0.225],
    "camera_icon": [0.619, 0.119],
    "widgets_open": {"from": [0.15, 0.50], "to": [0.88, 0.50], "dur": 0.25, "settle": 0.8},
    "widgets_close": {"from": [0.85, 0.50], "to": [0.15, 0.50], "dur": 0.25, "settle": 0.7},
    "home_next": {"from": [0.85, 0.50], "to": [0.15, 0.50], "dur": 0.28, "settle": 0.7},
    "home_back": {"from": [0.15, 0.50], "to": [0.85, 0.50], "dur": 0.28, "settle": 0.7},
    "app_library_open": {"from": [0.85, 0.50], "to": [0.15, 0.50], "dur": 0.25, "settle": 0.8},
    "app_library_scroll_down": {"from": [0.50, 0.78], "to": [0.50, 0.25], "dur": 0.35, "settle": 0.6},
    "app_library_scroll_up": {"from": [0.50, 0.25], "to": [0.50, 0.78], "dur": 0.35, "settle": 0.6},
    "cc_open": {"from": [0.88, 0.02], "to": [0.88, 0.45], "dur": 0.22, "settle": 0.8},
    "cc_close_settle": 0.7,
    "settings_scroll_down": {"from": [0.50, 0.78], "to": [0.50, 0.22], "dur": 0.35, "settle": 0.5},
    "settings_scroll_up": {"from": [0.50, 0.22], "to": [0.50, 0.78], "dur": 0.35, "settle": 0.5},
    "settings_settle": 1.4,
    "camera_settle": 2.2,
    "home_settle": 0.7,
    "camera_home_settle": 0.8,
}


def load_layout(path=None):
    """Return DEFAULT_LAYOUT merged with optional JSON override file."""
    layout = deepcopy(DEFAULT_LAYOUT)
    if path is None:
        return layout
    with open(path, encoding="utf-8") as fh:
        override = json.load(fh)
    if not isinstance(override, dict):
        raise ValueError(f"layout override must be a JSON object: {path}")
    for key, val in override.items():
        if key not in layout:
            raise ValueError(f"unknown layout key {key!r} in {path}")
        if isinstance(layout[key], dict) and isinstance(val, dict):
            layout[key].update(val)
        else:
            layout[key] = val
    return layout


def _swipe_op(spec, repeat=1):
    x1, y1 = spec["from"]
    x2, y2 = spec["to"]
    return {
        "op": "swipe",
        "from": [float(x1), float(y1)],
        "to": [float(x2), float(y2)],
        "dur": float(spec["dur"]),
        "repeat": int(repeat),
    }


def build_steps(layout, profile="full"):
    """Build benchmark steps for profile: 'full' (17 steps), 'active', or 'camera'."""
    if profile not in PROFILES:
        raise ValueError(f"unknown profile {profile!r}; expected one of {PROFILES}")
    pages = max(1, int(layout["home_pages"]))
    sx, sy = layout["settings_icon"]
    cx, cy = layout["camera_icon"]
    home_s = float(layout["home_settle"])
    if profile == "camera":
        return [
            {
                "name": "00_home_reset",
                "scene": "home",
                "actions": [{"op": "key", "key": "home", "repeat": 2, "pause": 0.3}],
                "settle": 0.4,
                "expect_change": False,
            },
            {
                "name": "01_camera_open",
                "scene": "camera",
                "actions": [{"op": "tap", "at": [float(cx), float(cy)]}],
                "settle": max(2.2, float(layout["camera_settle"])),
                "expect_change": True,
            },
            {
                "name": "02_camera_home",
                "scene": "camera",
                "actions": [{"op": "key", "key": "home", "repeat": 1, "pause": 0.0}],
                "settle": 0.4,
                "expect_change": True,
            },
        ]
    steps = [
        {
            "name": "00_home_reset",
            "scene": "home",
            "actions": [{"op": "key", "key": "home", "repeat": 2, "pause": 0.3}],
            "settle": 0.6,
            "expect_change": False,
        },
        {
            "name": "01_widgets_open",
            "scene": "widgets",
            "actions": [_swipe_op(layout["widgets_open"])],
            "settle": float(layout["widgets_open"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "02_widgets_close",
            "scene": "widgets",
            "actions": [_swipe_op(layout["widgets_close"])],
            "settle": float(layout["widgets_close"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "03_home_swipe_next",
            "scene": "home",
            "actions": [_swipe_op(layout["home_next"])],
            "settle": float(layout["home_next"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "04_home_swipe_back",
            "scene": "home",
            "actions": [_swipe_op(layout["home_back"])],
            "settle": float(layout["home_back"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "05_app_library_open",
            "scene": "app_library",
            "actions": [_swipe_op(layout["app_library_open"], repeat=pages)],
            "settle": float(layout["app_library_open"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "06_app_library_scroll_down",
            "scene": "app_library",
            "actions": [_swipe_op(layout["app_library_scroll_down"])],
            "settle": float(layout["app_library_scroll_down"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "07_app_library_scroll_up",
            "scene": "app_library",
            "actions": [_swipe_op(layout["app_library_scroll_up"])],
            "settle": float(layout["app_library_scroll_up"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "08_app_library_home",
            "scene": "app_library",
            "actions": [{"op": "key", "key": "home", "repeat": 1, "pause": 0.0}],
            "settle": home_s,
            "expect_change": True,
        },
        {
            "name": "09_cc_open",
            "scene": "cc",
            "actions": [_swipe_op(layout["cc_open"])],
            "settle": float(layout["cc_open"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "10_cc_close",
            "scene": "cc",
            # Swipe-up in the middle switches CC to Media/Now Playing on iOS 27; key home dismisses cleanly.
            "actions": [{"op": "key", "key": "home", "repeat": 1, "pause": 0.0}],
            "settle": float(layout["cc_close_settle"]),
            "expect_change": True,
        },
        {
            "name": "11_settings_open",
            "scene": "settings",
            "actions": [{"op": "tap", "at": [float(sx), float(sy)]}],
            "settle": float(layout["settings_settle"]),
            "expect_change": True,
        },
        {
            "name": "12_settings_scroll_down",
            "scene": "settings",
            "actions": [_swipe_op(layout["settings_scroll_down"], repeat=2)],
            "settle": float(layout["settings_scroll_down"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "13_settings_scroll_up",
            "scene": "settings",
            "actions": [_swipe_op(layout["settings_scroll_up"], repeat=2)],
            "settle": float(layout["settings_scroll_up"]["settle"]),
            "expect_change": True,
        },
        {
            "name": "14_settings_home",
            "scene": "settings",
            "actions": [{"op": "key", "key": "home", "repeat": 1, "pause": 0.0}],
            "settle": home_s,
            "expect_change": True,
        },
    ]
    if profile == "active":
        for step in steps:
            step["settle"] = 0.2 if step["name"] != "11_settings_open" else 0.5
        return steps
    steps.extend([
        {
            "name": "15_camera_open",
            "scene": "camera",
            "actions": [{"op": "tap", "at": [float(cx), float(cy)]}],
            "settle": float(layout["camera_settle"]),
            "expect_change": True,
        },
        {
            "name": "16_camera_home",
            "scene": "camera",
            "actions": [{"op": "key", "key": "home", "repeat": 1, "pause": 0.0}],
            "settle": float(layout["camera_home_settle"]),
            "expect_change": True,
        },
    ])
    return steps


def _paeth(a, b, c):
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def decode_png_sampled(path, stride=8):
    """Decode an 8-bit RGB or RGBA PNG using stdlib only and return sampled pixels.

    Returns (width, height, mean_luma, samples) where samples is a list of (r, g, b) tuples.
    """
    data = Path(path).read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"not a PNG file: {path}")
    pos = 8
    width = height = bit_depth = color_type = interlace = None
    idat = bytearray()
    while pos + 8 <= len(data):
        length = struct.unpack_from(">I", data, pos)[0]
        ctype = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _comp, _filt, interlace = struct.unpack(">IIBBBBB", chunk)
        elif ctype == b"IDAT":
            idat.extend(chunk)
        elif ctype == b"IEND":
            break
    if width is None or height is None:
        raise ValueError(f"PNG missing IHDR: {path}")
    if bit_depth != 8 or color_type not in (2, 6) or interlace != 0:
        raise ValueError(
            f"unsupported PNG format in {path}: bit_depth={bit_depth} color_type={color_type} interlace={interlace}"
        )
    bpp = 3 if color_type == 2 else 4
    row_len = width * bpp
    raw = zlib.decompress(bytes(idat))
    expected = height * (1 + row_len)
    if len(raw) < expected:
        raise ValueError(f"truncated PNG scanlines in {path}: {len(raw)} < {expected}")

    prev = bytearray(row_len)
    curr = bytearray(row_len)
    step = max(1, int(stride))
    samples = []
    luma_sum = 0.0
    in_pos = 0
    for y in range(height):
        ftype = raw[in_pos]
        in_pos += 1
        line = raw[in_pos:in_pos + row_len]
        in_pos += row_len
        if ftype == 0:
            curr[:] = line
        elif ftype == 1:
            for i in range(row_len):
                left = curr[i - bpp] if i >= bpp else 0
                curr[i] = (line[i] + left) & 0xFF
        elif ftype == 2:
            for i in range(row_len):
                curr[i] = (line[i] + prev[i]) & 0xFF
        elif ftype == 3:
            for i in range(row_len):
                left = curr[i - bpp] if i >= bpp else 0
                curr[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(row_len):
                left = curr[i - bpp] if i >= bpp else 0
                up = prev[i]
                up_left = prev[i - bpp] if i >= bpp else 0
                curr[i] = (line[i] + _paeth(left, up, up_left)) & 0xFF
        else:
            raise ValueError(f"unsupported PNG filter type {ftype} in {path}")
        if y % step == 0:
            for x in range(0, width, step):
                off = x * bpp
                r, g, b = curr[off], curr[off + 1], curr[off + 2]
                samples.append((r, g, b))
                luma_sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
        prev, curr = curr, prev
    mean_luma = luma_sum / len(samples) if samples else 0.0
    return width, height, mean_luma, samples


def image_diff_pct(prev_img, curr_img, threshold=12):
    """Return % of sampled pixels where any RGB channel differs by more than threshold."""
    pw, ph, _, ps = prev_img
    cw, ch, _, cs = curr_img
    if pw != cw or ph != ch or len(ps) != len(cs):
        return 100.0
    if not ps:
        return 0.0
    changed = 0
    for (pr, pg, pb), (cr, cg, cb) in zip(ps, cs):
        if abs(pr - cr) > threshold or abs(pg - cg) > threshold or abs(pb - cb) > threshold:
            changed += 1
    return 100.0 * changed / len(ps)


def detect_transport(requested="auto"):
    if requested in ("rish", "adb"):
        return requested
    if shutil.which("rish"):
        return "rish"
    if shutil.which("adb"):
        return "adb"
    raise RuntimeError("neither 'rish' (Shizuku) nor 'adb' found in PATH")


def shell_cmd(command, transport="auto", timeout=60, check=True):
    kind = detect_transport(transport)
    argv = ["rish", "-c", command] if kind == "rish" else ["adb", "shell", command]
    return subprocess.run(argv, capture_output=True, text=True, timeout=timeout, check=check)


def _is_port_listening(port, host="127.0.0.1"):
    try:
        with socket.create_connection((host, port), timeout=0.5):
            return True
    except OSError:
        return False


def enable_panel_port(port=27042, transport="auto"):
    cmd = (
        f"run-as {APP_PACKAGE} sh -c "
        f"'mkdir -p files; "
        f"if grep -qx -- \"--panel-port\" files/ikernel.args 2>/dev/null; then "
        f"  cat files/ikernel.args; "
        f"else "
        f"  printf \"--panel-port\\n{int(port)}\\n\" >> files/ikernel.args && cat files/ikernel.args; "
        f"fi'"
    )
    res = shell_cmd(cmd, transport=transport, timeout=20, check=True)
    listening = _is_port_listening(port)
    print(f"ikernel.args:\n{res.stdout.strip()}")
    print(f"port {port} listening: {listening}")
    if not listening:
        print("Restart iDroid once so ikernel picks up --panel-port.")
    return 0


def force_stop_app(transport="auto"):
    """Force-stop iDroid after benchmark data collection so it stops using background resources."""
    res = shell_cmd(f"am force-stop {APP_PACKAGE}", transport=transport, timeout=15, check=False)
    if res.returncode != 0:
        print(f"WARNING: failed to force-stop {APP_PACKAGE}: {(res.stderr or '').strip()}", file=sys.stderr)
        return False
    print(f"Force-stopped {APP_PACKAGE}.")
    return True


def ensure_foreground(transport="auto", bring_to_front=True):
    res = shell_cmd(
        "dumpsys activity activities | grep -a topResumedActivity",
        transport=transport,
        timeout=15,
        check=False,
    )
    out = (res.stdout or "").strip()
    if f"{APP_PACKAGE}/" in out:
        return True
    if bring_to_front:
        shell_cmd(
            f"am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "
            f"-n {APP_PACKAGE}/.MainActivity --activity-reorder-to-front",
            transport=transport,
            timeout=15,
            check=False,
        )
        time.sleep(1.2)
        res2 = shell_cmd(
            "dumpsys activity activities | grep -a topResumedActivity",
            transport=transport,
            timeout=15,
            check=False,
        )
        out2 = (res2.stdout or "").strip()
        if f"{APP_PACKAGE}/" in out2:
            return True
        out = out2 or out
    print(f"WARNING: {APP_PACKAGE} does not appear foreground ({out or 'empty'})", file=sys.stderr)
    return False


def _send_key(sock, name, hold_s=0.08):
    usage = {"power": 0x30, "volup": 0xE9, "voldown": 0xEA, "home": 0x40}[name]
    sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, usage, 1, 0))
    time.sleep(hold_s)
    sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, usage, 0, 0))


def _send_tap(sock, x, y, hold_s=0.08):
    panel.touch(sock, 0, x, y)
    time.sleep(hold_s)
    panel.touch(sock, 2, x, y)


def _send_swipe(sock, x1, y1, x2, y2, dur, swipe_hz):
    steps = panel.swipe_steps(dur, swipe_hz)
    panel.touch(sock, 0, x1, y1)
    t0 = time.monotonic()
    for k in range(1, steps + 1):
        remaining = t0 + dur * k / steps - time.monotonic()
        if remaining > 0:
            time.sleep(remaining)
        frac = k / steps
        panel.touch(sock, 1, x1 + (x2 - x1) * frac, y1 + (y2 - y1) * frac)
    panel.touch(sock, 2, x2, y2)


def run_step_actions(sock, step, swipe_hz=DEFAULT_SWIPE_HZ):
    for action in step["actions"]:
        op = action["op"]
        if op == "key":
            repeat = int(action.get("repeat", 1))
            pause = float(action.get("pause", 0.0))
            for idx in range(repeat):
                _send_key(sock, action["key"])
                if idx + 1 < repeat and pause > 0:
                    time.sleep(pause)
        elif op == "tap":
            x, y = action["at"]
            _send_tap(sock, x, y)
        elif op == "swipe":
            repeat = int(action.get("repeat", 1))
            x1, y1 = action["from"]
            x2, y2 = action["to"]
            dur = float(action["dur"])
            for idx in range(repeat):
                _send_swipe(sock, x1, y1, x2, y2, dur, swipe_hz)
                if idx + 1 < repeat:
                    time.sleep(0.18)
        else:
            raise ValueError(f"unknown action op: {op!r}")


def capture_shot(dst_path, shot_mode="screencap", frames=None, transport="auto"):
    dst = Path(dst_path)
    dst.parent.mkdir(parents=True, exist_ok=True)
    if shot_mode == "panel":
        if frames is None:
            raise ValueError("panel shot mode requires an active Frames reader")
        w, h, _seq, rgba = frames.settled(0.6, after=time.monotonic())
        panel.write_png(str(dst), w, h, rgba)
        return dst
    if shot_mode != "screencap":
        raise ValueError(f"unknown shot mode: {shot_mode!r}")

    shared = str(dst).startswith("/storage/emulated/0/")
    remote_dst = str(dst) if shared else f"/storage/emulated/0/Download/idroid-bench-tmp-{dst.name}"
    q_remote = shlex.quote(remote_dst)
    q_dir = shlex.quote(str(Path(remote_dst).parent))
    cmd = (
        f"mkdir -p {q_dir} && screencap -p {TMP_SHOT_PATH} && "
        f"cp {TMP_SHOT_PATH} {q_remote}; rc=$?; rm -f {TMP_SHOT_PATH}; exit $rc"
    )
    shell_cmd(cmd, transport=transport, timeout=30, check=True)
    if not shared:
        shutil.copy2(remote_dst, dst)
        Path(remote_dst).unlink(missing_ok=True)
    return dst


def pull_logs(out_dir, transport="auto", logcat_since=None):
    """Copy gpu-host.log, ikernel.log, and logcat via /data/local/tmp -> out_dir."""
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    shared_out = out if str(out).startswith("/storage/emulated/0/") else DEFAULT_DOWNLOAD_DIR / f"idroid-bench-logs-{int(time.time())}"
    since_opt = f"-T {shlex.quote(logcat_since)} " if logcat_since else ""
    files = [
        ("gpu-host.log", f"run-as {APP_PACKAGE} sh -c 'cat files/gpu-host.log' > /data/local/tmp/idroid-gpu-host.log"),
        ("ikernel.log", f"run-as {APP_PACKAGE} sh -c 'cat files/ikernel.log' > /data/local/tmp/idroid-ikernel.log"),
        ("logcat.log", f"logcat -d {since_opt}-s iDroid:I iDroidCamera:I iDroidEncoder:I > /data/local/tmp/idroid-logcat.log"),
    ]
    tmp_names = {
        "gpu-host.log": "/data/local/tmp/idroid-gpu-host.log",
        "ikernel.log": "/data/local/tmp/idroid-ikernel.log",
        "logcat.log": "/data/local/tmp/idroid-logcat.log",
    }
    copied = {}
    for name, dump_cmd in files:
        tmp_path = tmp_names[name]
        dst = shared_out / name
        q_dst = shlex.quote(str(dst))
        q_dir = shlex.quote(str(shared_out))
        cmd = f"mkdir -p {q_dir} && {dump_cmd} && cp {tmp_path} {q_dst}; rc=$?; rm -f {tmp_path}; exit $rc"
        res = shell_cmd(cmd, transport=transport, timeout=45, check=False)
        if res.returncode != 0:
            print(f"WARNING: failed to pull {name}: {res.stderr.strip()}", file=sys.stderr)
            continue
        final_dst = out / name
        if shared_out != out:
            shutil.copy2(dst, final_dst)
            dst.unlink(missing_ok=True)
        copied[name] = final_dst
    if shared_out != out:
        try:
            shared_out.rmdir()
        except OSError:
            pass
    return copied


def verify_steps(
    steps,
    out_dir,
    sock,
    swipe_hz=DEFAULT_SWIPE_HZ,
    min_diff=DEFAULT_MIN_DIFF_PCT,
    shot_mode="screencap",
    frames=None,
    transport="auto",
    shot_fn=None,
    decode_fn=decode_png_sampled,
):
    """Run one cycle, capture PNG after every step, and flag steps below min_diff."""
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    take = shot_fn or (lambda p: capture_shot(p, shot_mode=shot_mode, frames=frames, transport=transport))

    results = []
    prev_img = None
    misses = 0
    for step in steps:
        run_step_actions(sock, step, swipe_hz=swipe_hz)
        if step["settle"] > 0:
            time.sleep(step["settle"])
        shot_path = out / f"step_{step['name']}.png"
        take(shot_path)
        img = decode_fn(shot_path)
        diff = None if prev_img is None else image_diff_pct(prev_img, img)
        expect = bool(step.get("expect_change", True))
        ok = True if (diff is None or not expect) else diff >= min_diff
        if not ok:
            misses += 1
        rec = {
            "name": step["name"],
            "scene": step["scene"],
            "path": str(shot_path),
            "size": [img[0], img[1]],
            "mean_luma": round(img[2], 2),
            "diff_pct": None if diff is None else round(diff, 2),
            "expect_change": expect,
            "status": "OK" if ok else "MISS",
        }
        results.append(rec)
        diff_txt = "  base" if diff is None else f"{diff:5.2f}%"
        print(f"[{rec['status']:4s}] {step['name']:28s} scene={step['scene']:11s} diff={diff_txt} luma={rec['mean_luma']:5.1f} -> {shot_path}")
        prev_img = img

    summary = {"min_diff_pct": min_diff, "misses": misses, "steps": results}
    (out / "verify_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return summary


def collect_device_meta(transport="auto"):
    """Best-effort snapshot of battery %, temperature, and MemAvailable."""
    meta = {"timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    try:
        res = shell_cmd(
            "dumpsys battery | grep -E 'level:|temperature:'; "
            "grep -m1 MemAvailable /proc/meminfo",
            transport=transport,
            timeout=10,
            check=False,
        )
        for line in (res.stdout or "").splitlines():
            s = line.strip()
            if s.startswith("level:"):
                meta["battery_pct"] = int(s.split(":", 1)[1].strip())
            elif s.startswith("temperature:"):
                meta["battery_temp_c"] = round(int(s.split(":", 1)[1].strip()) / 10.0, 1)
            elif s.startswith("MemAvailable:"):
                parts = s.split()
                if len(parts) >= 2:
                    meta["mem_available_kib"] = int(parts[1])
    except Exception:
        pass
    return meta


def _find_sf_layer(transport="auto"):
    res = shell_cmd(
        "dumpsys SurfaceFlinger --list | grep -a -oE 'iDroid panel#[0-9]+' | head -n 1",
        transport=transport,
        timeout=15,
        check=False,
    )
    hit = (res.stdout or "").strip().splitlines()
    if hit and re.fullmatch(r"iDroid panel#\d+", hit[0].strip()):
        return hit[0].strip()
    res = shell_cmd("dumpsys SurfaceFlinger --list", transport=transport, timeout=15, check=False)
    lines = [ln.strip() for ln in (res.stdout or "").splitlines() if ln.strip()]
    for ln in lines:
        m = re.search(r"iDroid panel#\d+", ln)
        if m:
            return m.group(0)
    candidates = [ln for ln in lines if APP_PACKAGE in ln]
    for pref in ("iDroid panel", "SurfaceView", APP_PACKAGE):
        for ln in candidates:
            if pref in ln:
                print(
                    f"WARNING: 'iDroid panel#<id>' not found; falling back to layer {ln!r}",
                    file=sys.stderr,
                )
                return ln
    if candidates:
        print(
            f"WARNING: 'iDroid panel#<id>' not found; falling back to layer {candidates[0]!r}",
            file=sys.stderr,
        )
        return candidates[0]
    return None


class SfLatencySampler:
    """Polls overlapping `dumpsys SurfaceFlinger --latency` snapshots on a background thread."""

    def __init__(self, out_path, transport="auto", interval_s=0.2):
        self.out_path = Path(out_path)
        self.transport = transport
        self.interval_s = interval_s
        self.stop_event = threading.Event()
        self.layer = None
        self.thread = None
        self._chunks = []

    def start(self):
        try:
            self.layer = _find_sf_layer(self.transport)
        except Exception:
            self.layer = None
        if not self.layer:
            return False
        try:
            shell_cmd(
                f"dumpsys SurfaceFlinger --latency-clear {shlex.quote(self.layer)}",
                transport=self.transport,
                timeout=10,
                check=False,
            )
        except Exception:
            pass
        self.thread = threading.Thread(target=self._run, name="sf-latency", daemon=True)
        self.thread.start()
        return True

    def _run(self):
        q_layer = shlex.quote(self.layer)
        while not self.stop_event.is_set():
            try:
                res = shell_cmd(
                    f"dumpsys SurfaceFlinger --latency {q_layer}",
                    transport=self.transport,
                    timeout=10,
                    check=False,
                )
                if res.returncode == 0 and (res.stdout or "").strip():
                    self._chunks.append(res.stdout.strip() + "\n")
            except Exception:
                pass
            self.stop_event.wait(self.interval_s)

    def stop(self):
        self.stop_event.set()
        if self.thread is not None:
            self.thread.join(timeout=5)
        if self._chunks:
            self.out_path.write_text("".join(self._chunks), encoding="utf-8")
            return self.out_path
        return None


def run_benchmark(
    steps,
    out_dir,
    sock,
    duration_s=DEFAULT_DURATION_S,
    swipe_hz=DEFAULT_SWIPE_HZ,
    shot_mode="screencap",
    frames=None,
    transport="auto",
    no_logs=False,
    compare_path=None,
    force_stop=True,
    profile="full",
    sf_latency=False,
):
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    logcat_since = None
    try:
        dt_res = shell_cmd("date '+%m-%d %H:%M:%S.000'", transport=transport, timeout=10, check=False)
        if dt_res.returncode == 0 and (dt_res.stdout or "").strip():
            logcat_since = dt_res.stdout.strip().splitlines()[-1].strip()
    except Exception:
        logcat_since = None
    meta_start = collect_device_meta(transport=transport)
    capture_shot(out / "start.png", shot_mode=shot_mode, frames=frames, transport=transport)
    sf_sampler = SfLatencySampler(out / "sf_latency.txt", transport=transport) if sf_latency else None
    sf_path = None
    if sf_sampler is not None:
        if sf_sampler.start():
            print(f"Sampling SurfaceFlinger latency for layer: {sf_sampler.layer}")
        else:
            print("WARNING: could not find SurfaceFlinger layer for --sf-latency", file=sys.stderr)
            sf_sampler = None
    t0 = time.monotonic()
    deadline = t0 + max(1.0, float(duration_s))
    cycles = 0
    try:
        if profile == "camera" and len(steps) == 3:
            run_step_actions(sock, steps[0], swipe_hz=swipe_hz)
            if steps[0]["settle"] > 0:
                time.sleep(steps[0]["settle"])
            run_step_actions(sock, steps[1], swipe_hz=swipe_hz)
            remaining = deadline - time.monotonic()
            if remaining > 0:
                time.sleep(remaining)
            run_step_actions(sock, steps[2], swipe_hz=swipe_hz)
            if steps[2]["settle"] > 0:
                time.sleep(steps[2]["settle"])
            cycles = 1
        else:
            while time.monotonic() < deadline:
                for step in steps:
                    if time.monotonic() >= deadline:
                        break
                    run_step_actions(sock, step, swipe_hz=swipe_hz)
                    if step["settle"] > 0:
                        time.sleep(step["settle"])
                cycles += 1
    finally:
        if sf_sampler is not None:
            sf_path = sf_sampler.stop()
    elapsed = time.monotonic() - t0
    meta_end = collect_device_meta(transport=transport)
    capture_shot(out / "end.png", shot_mode=shot_mode, frames=frames, transport=transport)
    (out / "meta.json").write_text(
        json.dumps(
            {
                "profile": profile,
                "duration_s": duration_s,
                "elapsed_s": round(elapsed, 2),
                "cycles": cycles,
                "swipe_hz": swipe_hz,
                "sf_layer": sf_sampler.layer if sf_sampler is not None else None,
                "start": meta_start,
                "end": meta_end,
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    print(f"Completed {cycles} cycle(s) [{profile}] in {elapsed:.1f} s (target {duration_s:.1f} s)")

    logs = None if no_logs else pull_logs(out, transport=transport, logcat_since=logcat_since)
    if force_stop:
        force_stop_app(transport=transport)
    if no_logs:
        return 0
    gpu_log = logs.get("gpu-host.log")
    if not gpu_log:
        print("ERROR: gpu-host.log could not be pulled", file=sys.stderr)
        return 1
    parser = TOOLS_DIR / "parse_bench_log.py"
    full_cmd = [sys.executable, str(parser), str(gpu_log)]
    if "ikernel.log" in logs:
        full_cmd.extend(["--ikernel", str(logs["ikernel.log"])])
    if "logcat.log" in logs:
        full_cmd.extend(["--logcat", str(logs["logcat.log"])])
    if sf_path is not None and sf_path.is_file():
        full_cmd.extend(["--sf", str(sf_path)])
    res = subprocess.run(full_cmd, capture_output=True, text=True, check=False)
    report = (res.stdout or "") + (res.stderr or "")
    (out / "report.txt").write_text(report, encoding="utf-8")
    print(report, end="")
    if compare_path:
        cmp_cmd = [sys.executable, str(parser), "--compare", str(compare_path), str(gpu_log)]
        cmp_res = subprocess.run(cmp_cmd, capture_output=True, text=True, check=False)
        cmp_report = (cmp_res.stdout or "") + (cmp_res.stderr or "")
        (out / "compare.txt").write_text(cmp_report, encoding="utf-8")
        print("\n" + cmp_report, end="")
        if res.returncode == 0:
            return cmp_res.returncode
    return res.returncode


def print_dry_run(steps):
    print(f"Unified Pixel 10 benchmark ({len(steps)} steps):")
    for idx, step in enumerate(steps):
        desc = []
        for a in step["actions"]:
            rep = f" x{a['repeat']}" if a.get("repeat", 1) > 1 else ""
            if a["op"] == "key":
                desc.append(f"key {a['key']}{rep}")
            elif a["op"] == "tap":
                desc.append(f"tap ({a['at'][0]:.3f}, {a['at'][1]:.3f}){rep}")
            else:
                desc.append(
                    f"swipe ({a['from'][0]:.3f}, {a['from'][1]:.3f})->({a['to'][0]:.3f}, {a['to'][1]:.3f}) {a['dur']:.2f}s{rep}"
                )
        print(f"  {idx:02d} {step['name']:28s} [{step['scene']:11s}] settle={step['settle']:.1f}s  {'; '.join(desc)}")


def parse_args(argv):
    ap = argparse.ArgumentParser(description="Unified screenshot-verified benchmark for iFrankel on Pixel 10.")
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--verify-steps", action="store_true", help="Run 1 cycle and screenshot + diff every step.")
    mode.add_argument("--run", action="store_true", help="Run timed benchmark loop, pull logs, and parse report.")
    mode.add_argument("--enable-panel-port", action="store_true", help="Write --panel-port 27042 to files/ikernel.args.")
    mode.add_argument("--dry-run", action="store_true", help="Print steps without connecting to the device.")
    ap.add_argument("--out", help="Output directory for screenshots, logs, and reports.")
    ap.add_argument("--layout", help="Optional JSON file overriding DEFAULT_LAYOUT coordinates/timings.")
    ap.add_argument("--profile", choices=PROFILES, default="full", help="Benchmark profile: full (default), active, or camera.")
    ap.add_argument("--sf-latency", action="store_true", help="Sample overlapping dumpsys SurfaceFlinger --latency during --run.")
    ap.add_argument("--swipe-hz", type=float, default=DEFAULT_SWIPE_HZ, help="Swipe touch-move rate (default 120).")
    ap.add_argument("--duration", type=float, default=None, help="Run duration in seconds (default 75, or 130 with --passes).")
    ap.add_argument("--passes", action="store_true", help="Default duration to 130 s for 2nd reims-vgpu passes tick.")
    ap.add_argument("--min-diff", type=float, default=DEFAULT_MIN_DIFF_PCT, help="Min pixel diff %% for expected change.")
    ap.add_argument("--shot-mode", choices=("screencap", "panel"), default="screencap")
    ap.add_argument("--transport", choices=("auto", "rish", "adb"), default="auto")
    ap.add_argument("--compare", help="Baseline gpu-host.log for parse_bench_log.py --compare.")
    ap.add_argument("--no-logs", action="store_true", help="Skip pulling logs after --run.")
    ap.add_argument("--no-bring-to-front", action="store_true", help="Do not launch iDroid to foreground before running.")
    ap.add_argument("--no-force-stop", action="store_true", help="Do not force-stop iDroid after collecting data.")
    ap.add_argument("--port", type=int, default=None, help="Override IDROID_PANEL_PORT (default 27042).")
    return ap.parse_args(argv)


def main(argv=None):
    args = parse_args(sys.argv[1:] if argv is None else argv)
    layout = load_layout(args.layout)
    steps = build_steps(layout, profile=args.profile)
    if args.dry_run:
        print_dry_run(steps)
        return 0
    port = args.port if args.port is not None else panel.panel_port()
    if args.enable_panel_port:
        return enable_panel_port(port=port, transport=args.transport)

    if not args.out:
        stamp = time.strftime("%Y%m%d-%H%M%S")
        out_dir = DEFAULT_DOWNLOAD_DIR / "idroid-bench" / stamp
    else:
        out_dir = Path(args.out)

    ensure_foreground(transport=args.transport, bring_to_front=not args.no_bring_to_front)
    sock = socket.create_connection(("127.0.0.1", port), timeout=10)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    frames = None
    try:
        if args.shot_mode == "panel":
            frames = panel.Frames(sock)
            frames.start()
        if args.verify_steps:
            summary = verify_steps(
                steps,
                out_dir,
                sock,
                swipe_hz=args.swipe_hz,
                min_diff=args.min_diff,
                shot_mode=args.shot_mode,
                frames=frames,
                transport=args.transport,
            )
            print(f"Summary: {len(summary['steps']) - summary['misses']}/{len(summary['steps'])} OK, {summary['misses']} MISS -> {out_dir / 'verify_summary.json'}")
            if not args.no_force_stop:
                force_stop_app(transport=args.transport)
            return 1 if summary["misses"] else 0
        default_dur = PASSES_DURATION_S if args.passes else (CAMERA_DURATION_S if args.profile == "camera" else DEFAULT_DURATION_S)
        duration = args.duration if args.duration is not None else default_dur
        return run_benchmark(
            steps,
            out_dir,
            sock,
            duration_s=duration,
            swipe_hz=args.swipe_hz,
            shot_mode=args.shot_mode,
            frames=frames,
            transport=args.transport,
            no_logs=args.no_logs,
            compare_path=args.compare,
            force_stop=not args.no_force_stop,
            profile=args.profile,
            sf_latency=args.sf_latency,
        )
    finally:
        panel._close_socket(sock)


if __name__ == "__main__":
    sys.exit(main())
