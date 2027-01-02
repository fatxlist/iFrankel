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
            self.assertAlmostEqual(gpu["stp_longest_all_max"], 90.0)
            self.assertEqual(gpu["low_frame_windows"], 1)
            # Uses last degradation snapshot.
            self.assertEqual(gpu["degradation"]["rt-translations"], 120)
            self.assertEqual(gpu["degradation"]["rt-pipelines-created"], 70)
            self.assertEqual(gpu["degradation"]["rt-textures-most"], 250)

            res = self._run(str(gpu_path))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("FPS (N>=10): count=3 med=80.0", res.stdout)
            self.assertIn("dropped=3 waits_for_release=3 max_held=6", res.stdout)
            self.assertIn("swap-to-pic ms (N>=10): count=3 med=12.0", res.stdout)
            self.assertIn("[all-windows max longest=90.0]", res.stdout)
            self.assertIn("(low-frame windows<10: 1)", res.stdout)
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
            self.assertIn("FramePace later: 0=0 1=1 2=0 3+=0 max=1", res.stdout)
            self.assertIn("frame pace: swap 12", res.stdout)

    def test_new_hid_drop_and_frame_pace_summary(self):
        ik_new = """\
hid: queue full, dropped DOWN (size=192, total=1, down=1, move=0, up=0, cancel=0)
hid: queue full, dropped MOVE (size=192, total=8, down=1, move=6, up=1, cancel=0)
frame pace: swap 12 asks for the refresh 16667 us after it was given, its picture kept 2 refreshes later; transit budget 3400 us
frame pace summary: swaps=100 later=[60,25,10,5] max_later=3 budget_us=2800
frame pace summary: swaps=50 later=[40,10,0,0] max_later=1 budget_us=2100
"""
        with tempfile.TemporaryDirectory() as tmp:
            gpu_path = self._write(tmp, "gpu-host.log", BASE_GPU_LOG)
            ik_path = self._write(tmp, "ikernel.log", ik_new)
            parsed = parse_bench_log.parse_ikernel_log(ik_path)
            self.assertTrue(parsed["hid_phase_seen"])
            self.assertEqual(parsed["hid_drop_lines"], 2)
            self.assertEqual(parsed["hid_total_drops"], 8)
            self.assertEqual(
                parsed["hid_phase_drops"],
                {"down": 1, "move": 6, "up": 1, "cancel": 0},
            )
            # Summary takes precedence over per-swap lines when present.
            self.assertEqual(parsed["frame_pace_later"], [100, 35, 10, 5])
            self.assertEqual(parsed["frame_pace_max_later"], 3)

            res = self._run(str(gpu_path), "--ikernel", str(ik_path))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn(
                "HID queue full: log_lines=2 total_drops=8 (down=1, move=6, up=1, cancel=0)",
                res.stdout,
            )
            self.assertIn("FramePace later: 0=100 1=35 2=10 3+=5 max=3", res.stdout)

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

    def test_wave12_telemetry_m2v_pipe_and_cache_modes(self):
        wave_log = """\
the display: active presentation backend: ahb
the display: 60 frames to the app in 1.00 s (60 presents asked, 60 released, 0 dropped, 0 waits for release, 3 held), ahb_peak 4
the display: 60 frames to the app in 1.00 s (60 presents asked, 60 released, 0 dropped, 0 waits for release, 2 held), ahb_peak 6
display link: skipped 5 (late 2, superseded 3), unlatched 1 in 2.00 s
display link: skipped 4 (late 1, superseded 3), unlatched 2 in 3.00 s
AHB waits in 2.00 s: acquire=10 (retries=3, max=4.50 ms), wait_for_fences=7 (max=2.25 ms), release_poll=5 (max=1.10 ms)
AHB waits in 3.00 s: acquire=20 (retries=1, max=6.75 ms), wait_for_fences=8 (max=1.50 ms), release_poll=4 (max=3.20 ms)
m2v-pipe: mono_ms=100 kind=render hit=0 dur_ms=14.8
m2v-pipe: mono_ms=120 kind=render hit=1 dur_ms=0.6
m2v-pipe: mono_ms=150 kind=compute hit=0 dur_ms=22.4
reims-vgpu: degradation counts: rt-translations 100, rt-translations-loaded 95, rt-pipelines-created 20, rt-pipeline-cache-hits 17, rt-pipeline-cache-misses 3, rt-creations-before-seed 0, rt-first-use-waits 4, rt-texture-block-sparse-blocks-most 12, rt-texture-block-sparse-bytes-most 65536
"""
        half_warm_log = """\
the display: 60 frames to the app in 1.00 s (60 presents asked, 60 released, 0 dropped, 0 waits for release, 3 held), ahb_peak 3
m2v-pipe: mono_ms=200 kind=render hit=0 dur_ms=9.2
reims-vgpu: degradation counts: rt-translations 200, rt-translations-loaded 180, rt-pipelines-created 120, rt-pipeline-cache-hits 20, rt-pipeline-cache-misses 80, rt-creations-before-seed 15, rt-first-use-waits 9, rt-texture-block-sparse-blocks-most 4, rt-texture-block-sparse-bytes-most 16384
"""
        cold_log = """\
the display: 60 frames to the app in 1.00 s (60 presents asked, 60 released, 0 dropped, 0 waits for release, 3 held)
reims-vgpu: degradation counts: rt-translations 1200, rt-translations-loaded 0, rt-pipelines-created 800, rt-pipeline-cache-hits 0, rt-pipeline-cache-misses 800
"""
        with tempfile.TemporaryDirectory() as tmp:
            warm_path = self._write(tmp, "warm.log", wave_log)
            half_path = self._write(tmp, "half.log", half_warm_log)
            cold_path = self._write(tmp, "cold.log", cold_log)

            warm = parse_bench_log.parse_gpu_log(warm_path)
            self.assertEqual(warm["presentation_backends"], ["ahb"])
            self.assertEqual(warm["ahb_peak"], 6)
            self.assertEqual(warm["display_link"]["skipped"], 9)
            self.assertEqual(warm["display_link"]["late"], 3)
            self.assertEqual(warm["display_link"]["superseded"], 6)
            self.assertEqual(warm["display_link"]["unlatched"], 3)
            self.assertAlmostEqual(warm["display_link"]["secs"], 5.0)
            self.assertEqual(warm["ahb_waits"]["acquire"], 30)
            self.assertEqual(warm["ahb_waits"]["acquire_retries"], 4)
            self.assertAlmostEqual(warm["ahb_waits"]["acquire_max_ms"], 6.75)
            self.assertEqual(warm["ahb_waits"]["wait_for_fences"], 15)
            self.assertAlmostEqual(warm["ahb_waits"]["wait_for_fences_max_ms"], 2.25)
            self.assertEqual(warm["ahb_waits"]["release_poll"], 9)
            self.assertAlmostEqual(warm["ahb_waits"]["release_poll_max_ms"], 3.20)
            self.assertEqual(warm["m2v_pipe"]["count"], 3)
            self.assertEqual(warm["m2v_pipe"]["misses"], 2)
            self.assertAlmostEqual(warm["m2v_pipe"]["max_dur_ms"], 22.4)
            self.assertAlmostEqual(warm["pipeline_cache_hit_rate"], 85.0)
            self.assertEqual(warm["cache_mode"], "TRUE_WARM")

            res = self._run(str(warm_path))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("Presentation backend: ahb", res.stdout)
            self.assertIn("AHB peak: 6", res.stdout)
            self.assertIn("Display link: skipped=9 (late=3, superseded=6) unlatched=3 in 5.00 s", res.stdout)
            self.assertIn("AHB waits (5.00 s): acquire=30 (retries=4, max=6.75 ms)", res.stdout)
            self.assertIn("m2v-pipe: count=3 misses=2 max_dur_ms=22.4", res.stdout)
            self.assertIn("Cache mode: TRUE_WARM", res.stdout)
            self.assertIn("Pipeline cache hit-rate: 85.0% (17/20)", res.stdout)
            self.assertIn("rt-pipeline-cache-hits: 17", res.stdout)
            self.assertIn("rt-pipeline-cache-misses: 3", res.stdout)
            self.assertIn("rt-creations-before-seed: 0", res.stdout)
            self.assertIn("rt-first-use-waits: 4", res.stdout)
            self.assertIn("rt-texture-block-sparse-blocks-most: 12", res.stdout)
            self.assertIn("rt-texture-block-sparse-bytes-most: 65536", res.stdout)

            res_cmp = self._run("--compare", str(half_path), str(warm_path))
            self.assertEqual(res_cmp.returncode, 0, res_cmp.stderr)
            self.assertIn("cache mode: base=HALF_WARM_REPLAY cand=TRUE_WARM", res_cmp.stdout)
            self.assertIn("pipeline cache hit-rate %", res_cmp.stdout)
            self.assertIn("+65.0pp", res_cmp.stdout)  # 20.0% -> 85.0%
            self.assertIn("rt-creations-before-seed", res_cmp.stdout)
            self.assertIn("rt-first-use-waits", res_cmp.stdout)
            self.assertIn("rt-texture-block-sparse-blocks-most", res_cmp.stdout)
            self.assertIn("rt-texture-block-sparse-bytes-most", res_cmp.stdout)
            self.assertIn("ahb_peak", res_cmp.stdout)
            self.assertIn("m2v-pipe count", res_cmp.stdout)

            cold = parse_bench_log.parse_gpu_log(cold_path)
            self.assertEqual(cold["cache_mode"], "COLD")

        # Direct heuristic edge cases.
        self.assertIsNone(parse_bench_log.classify_cache_mode({}))
        self.assertEqual(
            parse_bench_log.classify_cache_mode(
                {"rt-translations": 1500, "rt-pipeline-cache-hits": 2, "rt-pipeline-cache-misses": 500}
            ),
            "COLD",
        )
        self.assertEqual(
            parse_bench_log.classify_cache_mode(
                {"rt-translations": 10, "rt-translations-loaded": 10,
                 "rt-pipeline-cache-hits": 95, "rt-pipeline-cache-misses": 5,
                 "rt-creations-before-seed": 2}
            ),
            "HALF_WARM_REPLAY",
        )
        self.assertEqual(
            parse_bench_log.classify_cache_mode({}, precompile_seen=True),
            "HALF_WARM_REPLAY",
        )
        self.assertEqual(
            parse_bench_log.classify_cache_mode(
                {"rt-translations": 5, "rt-pipeline-cache-hits": 100, "rt-pipeline-cache-misses": 0}
            ),
            "TRUE_WARM",
        )

    def test_fps_active_logcat_and_sf_latency(self):
        gpu_log = """\
the display: 15 frames to the app in 1.00 s (15 presents asked, 15 released, 0 dropped, 0 waits for release, 2 held)
the display: 60 frames to the app in 1.00 s (60 presents asked, 60 released, 0 dropped, 0 waits for release, 3 held)
the display: 90 frames to the app in 1.00 s (90 presents asked, 90 released, 0 dropped, 0 waits for release, 4 held)
reims-vgpu: degradation counts: rt-cache-lookup-ns 208600000, rt-render-content-make-ns 430900000, rt-surface-pages-answer-ns 51100000, rt-inline-discards 120, rt-inline-discard-rej-vertex 50, rt-inline-discard-rej-pass 5
"""
        logcat = """\
01-01 00:00:01.000  100  100 I iDroid  : display link: skipped 2 (late 1, superseded 1), unlatched 3 in 2.00 s
01-01 00:00:01.500  100  100 I iDroidCamera: preview 1280x720: 30.0 fps, overwrites=1, write=1.1 ms
01-01 00:00:02.000  100  100 I iDroidCamera: preview 1920x1080: 59.4 fps, overwrites=2, write=1.8 ms
01-01 00:00:03.000  100  100 I iDroidCamera: preview 1920x1080: 60.0 fps, overwrites=0, write=1.5 ms
01-01 00:00:04.000  100  100 I iDroidEncoder: c2.exynos.h264.encoder encoded 600 frames (10s avgFps=59.9 avgKbps=14200 idr=10)
"""
        p = 8333333
        base_t = 1_000_000_000
        # Gaps: 1x, 1x, 3x (~25 ms), 5x (~41.7 ms) -> over_2x=2, over_33ms=1
        stamps = [base_t, base_t + p, base_t + 2 * p, base_t + 5 * p, base_t + 10 * p]
        sf_text = f"{p}\n" + "\n".join(f"{t} {t} {t - 2_000_000}" for t in stamps) + "\n"
        with tempfile.TemporaryDirectory() as tmp:
            gp = self._write(tmp, "gpu.log", gpu_log)
            lc = self._write(tmp, "logcat.log", logcat)
            sf = self._write(tmp, "sf.txt", sf_text)

            parsed_gpu = parse_bench_log.parse_gpu_log(gp)
            self.assertAlmostEqual(parsed_gpu["fps"]["median"], 60.0)
            self.assertAlmostEqual(parsed_gpu["fps_active"]["median"], 75.0)

            res = self._run(str(gp), "--logcat", str(lc), "--sf", str(sf))
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("FPS active (N>=30): count=2 med=75.0", res.stdout)
            self.assertIn("rt-cache-lookup-ns: 208600000", res.stdout)
            self.assertIn("rt-surface-pages-answer-ns: 51100000", res.stdout)
            self.assertIn("Display link: skipped=2 (late=1, superseded=1) unlatched=3 in 2.00 s", res.stdout)
            self.assertIn("Camera preview (1280x720, n=1): med=30.0 fps, overwrites=1", res.stdout)
            self.assertIn("Camera preview (1920x1080, n=2): med=59.7 fps, overwrites=2", res.stdout)
            self.assertIn("Camera encoder: frames=600 (10s avgFps=59.9 avgKbps=14200 idr=10)", res.stdout)
            self.assertIn("SurfaceFlinger glass:", res.stdout)
            self.assertIn("over_2x=2 over_33ms=1", res.stdout)

        # LTPO period switch fallback still computes gaps using min period.
        p1, p2 = 8333333, 24999999
        t0 = 1_000_000_000
        ltpo = (
            f"{p1}\n{t0} {t0} {t0 - 1_000_000}\n{t0 + p1} {t0 + p1} {t0 + p1 - 1_000_000}\n"
            f"{p2}\n{t0 + p1 + p2} {t0 + p1 + p2} {t0 + p1 + p2 - 1_000_000}\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            sf_ltpo = self._write(tmp, "sf_ltpo.txt", ltpo)
            parsed = parse_bench_log.parse_sf_latency(sf_ltpo)
            self.assertIsNone(parsed["error"])
            self.assertTrue(parsed["approx"])
            self.assertEqual(parsed["period_ns"], p1)
            self.assertEqual(parsed["frames"], 3)
            self.assertEqual(parsed["over_2x"], 1)


if __name__ == "__main__":
    unittest.main()
