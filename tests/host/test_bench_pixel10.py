# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for tools/bench_pixel10.py."""

import contextlib
import importlib.util
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import zlib

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("bench_pixel10", ROOT / "tools/bench_pixel10.py")
bench = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(bench)


def write_rgb_png(path, w, h, rgb_bytes):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(data, zlib.crc32(tag)))

    raw = bytearray()
    row_len = w * 3
    for y in range(h):
        raw.append(0)
        raw.extend(rgb_bytes[y * row_len:(y + 1) * row_len])
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    data = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw))) + chunk(b"IEND", b"")
    Path(path).write_bytes(data)


class BenchPixel10Test(unittest.TestCase):
    def test_build_steps_covers_all_required_scenes(self):
        steps = bench.build_steps(bench.load_layout())
        scenes = [s["scene"] for s in steps]
        for required in ("widgets", "home", "app_library", "cc", "settings", "camera"):
            self.assertIn(required, scenes)
        self.assertEqual(len(steps), 17)
        self.assertEqual(steps[0]["name"], "00_home_reset")
        self.assertEqual(steps[-1]["name"], "16_camera_home")

    def test_layout_override_updates_icon_coordinates(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = Path(tmp) / "layout.json"
            cfg.write_text(json.dumps({"settings_icon": [0.25, 0.75], "home_pages": 3}), encoding="utf-8")
            steps = bench.build_steps(bench.load_layout(cfg))
            settings = next(s for s in steps if s["name"] == "11_settings_open")
            app_lib = next(s for s in steps if s["name"] == "05_app_library_open")
            self.assertEqual(settings["actions"][0]["at"], [0.25, 0.75])
            self.assertEqual(app_lib["actions"][0]["repeat"], 3)

    def test_png_decoder_and_diff_rgb_and_rgba(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = Path(tmp) / "a.png"
            b = Path(tmp) / "b.png"
            c = Path(tmp) / "c.png"
            d = Path(tmp) / "d.png"
            bench.panel.write_png(str(a), 16, 16, bytes([20, 40, 60, 255] * 256))
            bench.panel.write_png(str(b), 16, 16, bytes([20, 40, 60, 255] * 256))
            bench.panel.write_png(str(c), 16, 16, bytes([220, 200, 180, 255] * 256))
            write_rgb_png(d, 16, 16, bytes([20, 40, 60] * 256))

            ia = bench.decode_png_sampled(a, stride=2)
            ib = bench.decode_png_sampled(b, stride=2)
            ic = bench.decode_png_sampled(c, stride=2)
            id_rgb = bench.decode_png_sampled(d, stride=2)
            self.assertEqual(bench.image_diff_pct(ia, ib), 0.0)
            self.assertEqual(bench.image_diff_pct(ia, id_rgb), 0.0)
            self.assertEqual(bench.image_diff_pct(ia, ic), 100.0)

    def test_verify_steps_flags_miss_and_passes_when_changed(self):
        steps = [
            {"name": "00_base", "scene": "home", "actions": [], "settle": 0.0, "expect_change": False},
            {"name": "01_move", "scene": "widgets", "actions": [], "settle": 0.0, "expect_change": True},
        ]
        sock = MagicMock()
        with tempfile.TemporaryDirectory() as tmp:
            same = bytes([10, 10, 10, 255] * 64)
            diff = bytes([240, 10, 10, 255] * 64)
            frames_miss = iter([same, same])
            with contextlib.redirect_stdout(io.StringIO()):
                miss_summary = bench.verify_steps(
                    steps,
                    Path(tmp) / "miss",
                    sock,
                    shot_fn=lambda p: bench.panel.write_png(str(p), 8, 8, next(frames_miss)),
                )
            self.assertEqual(miss_summary["misses"], 1)
            self.assertEqual(miss_summary["steps"][1]["status"], "MISS")

            frames_ok = iter([same, diff])
            with contextlib.redirect_stdout(io.StringIO()):
                ok_summary = bench.verify_steps(
                    steps,
                    Path(tmp) / "ok",
                    sock,
                    shot_fn=lambda p: bench.panel.write_png(str(p), 8, 8, next(frames_ok)),
                )
            self.assertEqual(ok_summary["misses"], 0)
            self.assertEqual(ok_summary["steps"][1]["status"], "OK")

    def test_dry_run_prints_all_steps(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = bench.main(["--dry-run"])
        self.assertEqual(rc, 0)
        text = buf.getvalue()
        self.assertIn("00_home_reset", text)
        self.assertIn("16_camera_home", text)
        self.assertIn("09_cc_open", text)

    def test_enable_panel_port_command(self):
        res = MagicMock(returncode=0, stdout="--panel-port\n27042\n")
        with patch.object(bench, "shell_cmd", return_value=res) as run, patch.object(
            bench, "_is_port_listening", return_value=False
        ), contextlib.redirect_stdout(io.StringIO()):
            rc = bench.enable_panel_port(27042, transport="rish")
        self.assertEqual(rc, 0)
        self.assertIn("files/ikernel.args", run.call_args.args[0])

    def test_run_benchmark_force_stops_after_pull_logs_and_respects_opt_out(self):
        calls = []
        with tempfile.TemporaryDirectory() as tmp:
            gpu_log = Path(tmp) / "gpu-host.log"
            gpu_log.write_text("", encoding="utf-8")

            def fake_pull(out_dir, transport="auto"):
                calls.append("pull_logs")
                return {"gpu-host.log": gpu_log}

            def fake_stop(transport="auto"):
                calls.append("force_stop")
                return True

            fake_proc = MagicMock(returncode=0, stdout="ok\n", stderr="")
            with patch.object(bench, "capture_shot"), patch.object(
                bench, "pull_logs", side_effect=fake_pull
            ), patch.object(bench, "force_stop_app", side_effect=fake_stop), patch.object(
                bench.subprocess, "run", return_value=fake_proc
            ), contextlib.redirect_stdout(io.StringIO()):
                rc_default = bench.run_benchmark(
                    [], tmp, MagicMock(), duration_s=0.01, force_stop=True
                )
                rc_skip = bench.run_benchmark(
                    [], tmp, MagicMock(), duration_s=0.01, force_stop=False
                )
        self.assertEqual(rc_default, 0)
        self.assertEqual(rc_skip, 0)
        self.assertEqual(calls, ["pull_logs", "force_stop", "pull_logs"])


if __name__ == "__main__":
    unittest.main()
