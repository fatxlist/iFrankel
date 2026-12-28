# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for tools/parse_bench_log.py using exact source log formats."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[2] / "tools/parse_bench_log.py"
sys.path.insert(0, str(SCRIPT.parent))
import parse_bench_log  # noqa: E402


BASE_GPU_LOG = """\
the display: live refresh 120.0 Hz (8333333 ns)
the display: 5 frames to the app in 1.00 s (5 presents asked, 5 released, 1 dropped, 2 waits for release, 3 held)
the display: 60 frames to the app in 1.00 s (61 presents asked, 60 released, 0 dropped, 1 waits for release, 4 held)
the display: 80 frames to the app in 1.00 s (80 presents asked, 80 released, 2 dropped, 0 waits for release, 6 held)
the display: 100 frames to the app in 1.00 s (100 presents asked, 100 released, 0 dropped, 0 waits for release, 5 held)
the frame hint: 8 frames in 1.00 s took 50.0 ms from swap to picture at the median (longest 90.0) against 6.25 ms; 20 threads
the frame hint: 60 frames in 1.00 s took 10.0 ms from swap to picture at the median (longest 25.0) against 6.25 ms; 31 threads
the frame hint: 80 frames in 1.00 s took 12.0 ms from swap to picture at the median (longest 30.0) against 6.25 ms; 31 threads
the frame hint: 100 frames in 1.00 s took 20.0 ms from swap to picture at the median (longest 45.0) against 6.25 ms; 31 threads
the frame hint: 2 presents timed out waiting for the window's draw in 1.00 s
the frame hint: 3 presents timed out waiting for the window's draw in 1.00 s
guest work: 30 samples, 10 above copy, 4200 us mean CPU, 1 errors
the display: live refresh 60.0 Hz (16666667 ns) deferred while idle (keeping 120.0 Hz)
reims-vgpu: degradation counts: rt-translations 100, rt-pipelines-created 50, rt-textures-most 200
reims-vgpu: degradation counts: rt-translations 120, rt-translations-loaded 80, rt-pipelines-created 70, rt-textures-most 250, rt-imports-live-most 42, rt-private-pool-bytes-most-at-take 900000000, rt-refused-metal 3, rt-imports-refused 5, rt-fallback-blit 2, rt-other 9
"""

CAND_GPU_LOG = """\
the display: 90 frames to the app in 1.00 s (90 presents asked, 90 released, 0 dropped, 0 waits for release, 3 held)
the display: 120 frames to the app in 1.00 s (120 presents asked, 120 released, 1 dropped, 0 waits for release, 4 held)
the frame hint: 90 frames in 1.00 s took 8.0 ms from swap to picture at the median (longest 16.0) against 6.25 ms; 31 threads
the frame hint: 120 frames in 1.00 s took 10.0 ms from swap to picture at the median (longest 20.0) against 6.25 ms; 31 threads
the frame hint: 1 presents timed out waiting for the window's draw in 1.00 s
reims-vgpu: degradation counts: rt-translations 125, rt-pipelines-created 75, rt-textures-most 260
"""

COLD_CAND_GPU_LOG = """\
the display: 100 frames to the app in 1.00 s (100 presents asked, 100 released, 0 dropped, 0 waits for release, 3 held)
the frame hint: 100 frames in 1.00 s took 11.0 ms from swap to picture at the median (longest 22.0) against 6.25 ms; 31 threads
reims-vgpu: degradation counts: rt-translations 1500, rt-pipelines-created 900, rt-textures-most 260
"""

IKERNEL_LOG = """\
display path: gpu-host direct (fallbacks=0)
display path: cpu panel-link fallback (max 60 Hz, fallbacks=1)
display path: gpu-host direct (fallbacks=1)
hid: queue full, dropped event (size=192, total_drops=1)
hid: queue full, dropped event (size=192, total_drops=8)
frame pace: swap 12 asks for the refresh 16667 us after it was given, its picture kept 1 refreshes later; transit budget 3400 us
live refresh 120.0 Hz (8333333 ns)
live refresh 60.0 Hz (16666667 ns)
"""


class ParseBenchLogTest(unittest.TestCase):
    def _write(self, directory, name, content):
        path = Path(directory) / name
        path.write_text(content)
        return path

    def _run(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            capture_output=True,
            text=True,
            timeout=10,
            env=os.environ.copy(),
        )

    def test_single_gpu_log_parsing(self):
        with tempfile.TemporaryDirectory() as tmp:
            gpu_path = self._write(tmp, "gpu-host.log", BASE_GPU_LOG)
            gpu = parse_bench_log.parse_gpu_log(gpu_path)
            self.assertIsNone(gpu["error"])
            self.assertFalse(gpu["empty"])
            # 5-frame line is excluded from FPS stats, but totals include all display lines.
            self.assertEqual(gpu["fps"]["count"], 3)
            self.assertAlmostEqual(gpu["fps"]["median"], 80.0)
            self.assertAlmostEqual(gpu["fps"]["max"], 100.0)
            self.assertAlmostEqual(gpu["fps"]["p5"], 62.0)
            self.assertAlmostEqual(gpu["fps"]["p95"], 98.0)
            self.assertEqual(gpu["dropped"], 3)
            self.assertEqual(gpu["waits_for_release"], 3)
            self.assertEqual(gpu["max_held"], 6)
            self.assertEqual(gpu["timeouts"], 5)
            self.assertEqual(gpu["guest_work_samples"], 30)
            self.assertEqual(gpu["guest_work_bounds"], 10)
            self.assertEqual(gpu["guest_work_errors"], 1)
            # 8-frame hint line excluded.
            self.assertEqual(gpu["stp"]["count"], 3)
            self.assertAlmostEqual(gpu["stp"]["median"], 12.0)
            self.assertAlmostEqual(gpu["stp"]["max"], 20.0)
            self.assertAlmostEqual(gpu["stp_longest_max"], 45.0)
            # Uses last degradation snapshot.
            self.assertEqual(gpu["degradation"]["rt-translations"], 120)
            self.assertEqual(gpu["degradation"]["rt-pipelines-created"], 70)
            self.assertEqual(gpu["degradation"]["rt-textures-most"], 250)

            res = self._run(str(gpu_path))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("FPS (N>=10): count=3 med=80.0", res.stdout)
            self.assertIn("dropped=3 waits_for_release=3 max_held=6", res.stdout)
            self.assertIn("swap-to-pic ms (N>=10): count=3 med=12.0", res.stdout)
            self.assertIn("Present timeouts: 5", res.stdout)
            self.assertIn("rt-translations: 120", res.stdout)
            self.assertIn("rt-imports-live-most: 42", res.stdout)
            self.assertIn("rt-private-pool-bytes-most-at-take: 900000000", res.stdout)
            self.assertIn("rt-refused-metal: 3", res.stdout)
            self.assertIn("rt-imports-refused: 5", res.stdout)
            self.assertIn("rt-fallback-blit: 2", res.stdout)
            self.assertNotIn("rt-other:", res.stdout)
            self.assertIn("60.0 Hz (deferred, kept 120.0 Hz)", res.stdout)

    def test_ikernel_log_parsing(self):
        with tempfile.TemporaryDirectory() as tmp:
            gpu_path = self._write(tmp, "gpu-host.log", BASE_GPU_LOG)
            ik_path = self._write(tmp, "ikernel.log", IKERNEL_LOG)
            res = self._run(str(gpu_path), "--ikernel", str(ik_path))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("Display path(s): gpu-host direct (fallbacks=0)", res.stdout)
            self.assertIn("cpu panel-link fallback (max 60 Hz, fallbacks=1)", res.stdout)
            self.assertIn("Display fallbacks: 1", res.stdout)
            self.assertIn("HID queue full: log_lines=2 total_drops=8", res.stdout)
            self.assertIn("Refresh switches: 120.0 Hz -> 60.0 Hz", res.stdout)
            self.assertIn("FramePace lines: 1", res.stdout)
            self.assertIn("frame pace: swap 12", res.stdout)

    def test_compare_deltas_and_no_cold_warning(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = self._write(tmp, "base.log", BASE_GPU_LOG)
            cand = self._write(tmp, "cand.log", CAND_GPU_LOG)
            res = self._run("--compare", str(base), str(cand))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("FPS median", res.stdout)
            self.assertIn("+31.2%", res.stdout)  # 80.0 -> 105.0
            self.assertIn("-25.0%", res.stdout)  # 12.0 -> 9.0
            self.assertIn("-80.0%", res.stdout)  # timeouts 5 -> 1
            self.assertNotIn("WARNING: possible cold shader cache skew", res.stdout)

    def test_compare_cold_cache_warning(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = self._write(tmp, "base.log", BASE_GPU_LOG)
            cold = self._write(tmp, "cold.log", COLD_CAND_GPU_LOG)
            res = self._run("--compare", str(base), str(cold))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("WARNING: possible cold shader cache skew", res.stdout)
            self.assertIn("base=120 vs cand=1500", res.stdout)

        # Also warn when one side is 0 and the other is high.
        warn = parse_bench_log.check_cold_cache(
            {"rt-translations": 0}, {"rt-translations": 150}
        )
        self.assertIsNotNone(warn)
        # Small differences should not warn.
        self.assertIsNone(
            parse_bench_log.check_cold_cache(
                {"rt-translations": 10}, {"rt-translations": 15}
            )
        )

    def test_empty_and_missing_logs(self):
        with tempfile.TemporaryDirectory() as tmp:
            empty_gpu = self._write(tmp, "empty.log", "")
            empty_ik = self._write(tmp, "empty_ik.log", "   \n")
            missing = Path(tmp) / "does-not-exist.log"

            res = self._run(str(empty_gpu), "--ikernel", str(empty_ik))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("empty log (no data)", res.stdout)

            res_missing = self._run(str(missing), "--ikernel", str(missing))
            self.assertEqual(res_missing.returncode, 0, res_missing.stderr)
            self.assertIn("missing file:", res_missing.stdout)

            res_cmp = self._run("--compare", str(empty_gpu), str(missing))
            self.assertEqual(res_cmp.returncode, 0, res_cmp.stderr)
            self.assertIn("empty log (no data)", res_cmp.stdout)
            self.assertIn("missing file:", res_cmp.stdout)
            self.assertIn("n/a", res_cmp.stdout)


if __name__ == "__main__":
    unittest.main()
