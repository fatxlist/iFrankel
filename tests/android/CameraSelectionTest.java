// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import dev.idroid.panel.CameraSelection.Request;

public final class CameraSelectionTest {
    private static CameraSelection<String> scan(Request request, String... ids) {
        CameraSelection<String> cameras = new CameraSelection<>(request);
        for (String id : ids) {
            boolean front = id.startsWith("front");
            boolean wide = id.contains("wide");
            if (!cameras.needs(front, wide) || id.endsWith("unusable")) continue;
            cameras.add(id, front, wide);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    public static void main(String[] args) {
        String[] ids = {"back", "front", "wide-unusable", "back2", "wide", "wide2"};
        CameraSelection<String> inventory = scan(Request.INVENTORY, ids);
        if (!"back".equals(inventory.back) || !"front".equals(inventory.front) || !"wide".equals(inventory.wide))
            throw new AssertionError("a later logical camera must supply only the ultra wide lens");
        if (!inventory.back.equals(scan(Request.BACK, ids).selected())
                || !inventory.front.equals(scan(Request.FRONT, ids).selected())
                || !inventory.wide.equals(scan(Request.WIDE, ids).selected())
                || !inventory.wide.equals(scan(Request.PREFER_WIDE, ids).selected()))
            throw new AssertionError("live source disagrees with guest inventory");

        CameraSelection<String> logical = scan(Request.INVENTORY, "wide", "back", "front");
        if (!"wide".equals(logical.back) || !"wide".equals(logical.wide))
            throw new AssertionError("one logical camera may serve both rear lenses");
        String[] ordinary = {"front-wide", "back", "wide-unusable"};
        if (scan(Request.WIDE, ordinary).selected() != null)
            throw new AssertionError("no rear ultra wide");
        if (!"back".equals(scan(Request.PREFER_WIDE, ordinary).selected()))
            throw new AssertionError("stale preference must fall back to ordinary rear camera");

        // Zoom baseline translation: normal wide (1.0x) and ultra-wide (0.6x).
        assertClose(CameraSelection.effectiveZoomRatio(null, 1.0f, 0.6f, 20.0f), 1.0f, "wide 1x");
        assertClose(CameraSelection.effectiveZoomRatio(null, 3.0f, 0.6f, 20.0f), 3.0f, "wide 3x");
        assertClose(CameraSelection.effectiveZoomRatio(null, 25.0f, 0.6f, 20.0f), 20.0f, "wide clamp");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 1.0f, 0.6f, 20.0f), 0.6f, "ultra-wide 1x stays 0.6x");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 2.0f, 0.6f, 20.0f), 1.2f, "ultra-wide 2x");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 5.0f, 0.6f, 20.0f), 3.0f, "ultra-wide 5x");
        if (CameraSelection.effectiveZoomRatio(0.6f, null, 0.6f, 20.0f) != 0.6f)
            throw new AssertionError("null guest zoom must preserve baseline");
        if (CameraSelection.effectiveZoomRatio(null, 3.0f, null, null) != null)
            throw new AssertionError("unsupported zoom range must leave ratio null");
        assertClose(CameraSelection.maxGuestZoom(null, 0.6f, 20.0f), 20.0f, "max guest zoom wide");
        assertClose(CameraSelection.maxGuestZoom(0.6f, 0.6f, 12.0f), 20.0f, "max guest zoom ultra-wide");
        assertClose(CameraSelection.maxGuestZoom(null, null, null), 1.0f, "unsupported max guest zoom");
        assertClose(CameraSelection.minGuestZoom(null, 0.556f, 20.0f), 0.556f, "min guest zoom wide");
        assertClose(CameraSelection.minGuestZoom(0.556f, 0.556f, 20.0f), 1.0f, "min guest zoom ultra-wide");
        assertClose(CameraSelection.minGuestZoom(null, 1.0f, 10.0f), 1.0f, "min guest zoom 1x range");
        assertClose(CameraSelection.minGuestZoom(null, null, null), 1.0f, "unsupported min guest zoom");
        assertClose(CameraSelection.effectiveZoomRatio(null, 0.5f, 0.556f, 20.0f), 0.556f, "wide sub-1x clamp");

        // 60 fps capability advertisement and AE FPS range selection.
        int[] lo60 = {15, 24, 15, 30, 15, 60};
        int[] hi60 = {15, 24, 30, 30, 60, 60};
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 0L) != 60)
            throw new AssertionError("capable device must advertise 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 16_666_666L) != 60)
            throw new AssertionError("fast preview with fast paired YUV still must advertise 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 33_333_333L) != 30)
            throw new AssertionError("fast preview paired with 30 fps YUV still must cap at 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(true, lo60, hi60, 16_666_666L, 0L) != 30)
            throw new AssertionError("constrained device must stay at 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 33_333_333L, 0L) != 30)
            throw new AssertionError("30 fps preview sensor must advertise 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, new int[]{15, 30}, new int[]{30, 30}, 16_666_666L, 0L) != 30)
            throw new AssertionError("no 60 fps AE range must advertise 30 fps");

        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 30) != -1)
            throw new AssertionError("<= 30 fps request should use default AE range");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 50) != -1)
            throw new AssertionError("intermediate 50 fps request must not round up to 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 50, 50) != -1)
            throw new AssertionError("fixed 50 fps request must not round up to 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 60, 60) != 5)
            throw new AssertionError("60/60 request should pick [60, 60]");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 60) != 4)
            throw new AssertionError("15/60 request should pick [15, 60]");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 30, 60) != 4)
            throw new AssertionError("30/60 request without [30, 60] should prefer [15, 60] over fixed [60, 60]");
        if (CameraSelection.selectFpsRangeIndex(new int[]{15, 30}, new int[]{30, 30}, 60, 60) != -1)
            throw new AssertionError("camera without >30 fps range must return -1");

        // Ranges above 60 fps only ([90, 90] or [30, 120]) must not be advertised or selected as 60 fps.
        int[] lo90 = {30, 90}, hi90 = {30, 90};
        int[] lo120 = {30, 30}, hi120 = {30, 120};
        if (CameraSelection.advertisedMaxFrameRate(false, lo90, hi90, 16_666_666L, 0L) != 30)
            throw new AssertionError("90 fps only range must not advertise 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo90, hi90, 60, 60) != -1)
            throw new AssertionError("90 fps only range must not be selected for 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo120, hi120, 16_666_666L, 0L) != 30)
            throw new AssertionError("120 fps only range must not advertise 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo120, hi120, 60, 60) != -1)
            throw new AssertionError("120 fps only range must not be selected for 60 fps");

        // 30 fps preview AE FPS range lock: prefer fixed [30, 30], else highest lower >= 24 with upper == 30.
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{15, 24, 30}, new int[]{30, 30, 30}) != 2)
            throw new AssertionError("preview 30 fps should pick fixed [30, 30]");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{15, 24}, new int[]{30, 30}) != 1)
            throw new AssertionError("preview 30 fps without [30, 30] should pick [24, 30]");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{15}, new int[]{30}) != -1)
            throw new AssertionError("preview 30 fps should reject [15, 30] only");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{30, 15}, new int[]{60, 60}) != -1)
            throw new AssertionError("preview 30 fps should reject 60 fps ranges");
        if (CameraSelection.selectPreview30FpsRangeIndex(null, new int[]{30}) != -1)
            throw new AssertionError("null lowers must return -1");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{30}, null) != -1)
            throw new AssertionError("null uppers must return -1");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{}, new int[]{}) != -1)
            throw new AssertionError("empty ranges must return -1");
        if (CameraSelection.selectPreview30FpsRangeIndex(new int[]{30, 24}, new int[]{30}) != -1)
            throw new AssertionError("mismatched lengths must return -1");

        // Distinct rear camera IDs with different FPS capabilities under Prefer Ultra Wide.
        if (!"wide-30".equals(CameraSelection.rearCapabilitySource(true, "back-60", "wide-30")))
            throw new AssertionError("Prefer Ultra Wide must use wide source for Back Camera FPS capability");
        if (!"back-60".equals(CameraSelection.rearCapabilitySource(false, "back-60", "wide-30")))
            throw new AssertionError("normal rear mode must use back source for Back Camera FPS capability");
        if (!"back-60".equals(CameraSelection.rearCapabilitySource(true, "back-60", null)))
            throw new AssertionError("missing wide source must fall back to back source");

        // A still bigger than the preview is bought with memory, by phone class. 12 MP is the
        // size CameraLink.stillSize() records as an LMK on an 8 GB phone, and the README calls
        // 4 GB experimental, so neither class may be handed a bigger stream than it has today.
        if (CameraSelection.stillBudgetPixels(0) != 0)
            throw new AssertionError("unknown memory must leave the still at the preview");
        if (CameraSelection.stillBudgetPixels(4L << 30) != 0)
            throw new AssertionError("4 GB must keep the still at the preview");
        if (CameraSelection.stillBudgetPixels(6L << 30) != 0)
            throw new AssertionError("6 GB, the README's minimum, must keep the still at the preview");
        if (CameraSelection.stillBudgetPixels(8L << 30) <= 4_000_000L)
            throw new AssertionError("8 GB must be able to hold a still larger than the preview");
        if (CameraSelection.stillBudgetPixels(8L << 30) >= 12_000_000L)
            throw new AssertionError("8 GB must stay under the 12 MP measured to trigger the LMK");
        if (CameraSelection.stillBudgetPixels(12L << 30) < 12_000_000L)
            throw new AssertionError("12 GB must be able to hold a 12 MP still");

        // An upgrade has to be a real one, counted the way selectSize() counts usable pixels, so a
        // slightly larger number does not buy a second stream and the memory that comes with it.
        if (CameraSelection.usablePixels(1440, 1080) != 1440L * 1080)
            throw new AssertionError("a 4:3 frame is usable whole");
        if (CameraSelection.usablePixels(1920, 1080) != 1440L * 1080)
            throw new AssertionError("a 16:9 frame is usable only as its 4:3 crop");
        if (CameraSelection.usablePixels(3264, 2448) < CameraSelection.usablePixels(1440, 1080) * 2)
            throw new AssertionError("an 8 MP still must be more than twice the preview");
        if (CameraSelection.usablePixels(1920, 1440) >= CameraSelection.usablePixels(1440, 1080) * 2)
            throw new AssertionError("1920x1440 is not a real upgrade over a 1440x1080 preview");

        // Logical telephoto display zoom mapping (Pixel 10 5x, 3x, 2x, custom, clamping, invalid).
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(4.27, 20.0f), 5.0, "Pixel 10 5x");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(2.8, 10.0f), 3.0, "3x tele");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(1.9, 5.0f), 2.0, "2x tele");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(1.4, 10.0f), 0.0, "1.4x cutoff");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(1.2, 10.0f), 0.0, "sub-1.4x");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(3.0, 1.4f), 0.0, "max zoom <= 1.4");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(Double.NaN, 10.0f), 0.0, "NaN optical");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(3.0, Float.NaN), 0.0, "NaN maxZoom");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(3.56, 10.0f), 3.6, "custom ratio");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(4.27, 4.0f), 4.0, "clamp to logicalMaxZoom");
        assertCloseDouble(CameraSelection.logicalTelephotoDisplayZoom(3.5, 2.5f), 2.5, "custom clamp to logicalMaxZoom");

        // 60 fps YUV preview size selection (Pixel 10: 4:3 is 30 fps only, 16:9 1920x1080 is 60 fps).
        int[] p10w = {1440, 1920, 1280, 3840};
        int[] p10h = {1080, 1080, 720, 2160};
        long[] p10d = {33_333_333L, 16_666_666L, 16_666_666L, 16_666_666L};
        if (CameraSelection.selectHighFpsPreviewSizeIndex(p10w, p10h, p10d, 1920, 1080) != 1)
            throw new AssertionError("Pixel 10 must pick 1920x1080 for 60 fps preview");
        if (CameraSelection.selectHighFpsPreviewSizeIndex(
                new int[]{1440, 1920}, new int[]{1080, 1440},
                new long[]{33_333_333L, 33_333_333L}, 1920, 1080) != -1)
            throw new AssertionError("30 fps only sizes must return -1");
        if (CameraSelection.selectHighFpsPreviewSizeIndex(
                new int[]{1280, 1440}, new int[]{720, 640},
                new long[]{16_666_666L, 16_666_666L}, 1920, 1080) != 0)
            throw new AssertionError("equal-area tie must prefer 16:9");
        if (CameraSelection.selectHighFpsPreviewSizeIndex(
                new int[]{1919, 1280}, new int[]{1080, 720},
                new long[]{16_666_666L, 16_666_666L}, 1920, 1080) != 1)
            throw new AssertionError("odd dimensions must be rejected");
        if (CameraSelection.selectHighFpsPreviewSizeIndex(
                new int[]{1920}, new int[]{1080}, new long[]{0L}, 1920, 1080) != -1)
            throw new AssertionError("zero minFrameDuration must be rejected");

        // Session reconfigure anti-loop guard after stepDownConfiguration().
        if (CameraSelection.shouldReconfigureSession(false, false, true, true))
            throw new AssertionError("matching geometry must not reconfigure");
        if (CameraSelection.shouldReconfigureSession(true, true, true, true))
            throw new AssertionError("matching geometry must not reconfigure even when request changed");
        if (!CameraSelection.shouldReconfigureSession(false, false, false, true))
            throw new AssertionError("preview mismatch without step-down must reconfigure");
        if (!CameraSelection.shouldReconfigureSession(false, false, true, false))
            throw new AssertionError("still mismatch without step-down must reconfigure");
        if (CameraSelection.shouldReconfigureSession(true, false, false, true))
            throw new AssertionError("stepped-down 30->60 preview fallback must not loop for same request");
        if (CameraSelection.shouldReconfigureSession(true, false, true, false))
            throw new AssertionError("stepped-down dropped still stream must not loop for same request");
        if (!CameraSelection.shouldReconfigureSession(true, true, false, true))
            throw new AssertionError("changing request (e.g. 60->30) must allow reconfigure after step-down");

        // Camera AVC encoder frame rate must agree with capability, request, and live negotiated range.
        if (CameraSelection.cameraEncoderRate(true, 60, 60) != 60)
            throw new AssertionError("capable 60/60/60 must select 60 fps encoder rate");
        if (CameraSelection.cameraEncoderRate(true, 60, 30) != 30)
            throw new AssertionError("stepped-down 30 fps live range must select 30 fps encoder rate");
        if (CameraSelection.cameraEncoderRate(true, 30, 60) != 30)
            throw new AssertionError("30 fps request must select 30 fps encoder rate");
        if (CameraSelection.cameraEncoderRate(false, 60, 60) != 30)
            throw new AssertionError("non-high-fps stream must select 30 fps encoder rate");
        if (CameraSelection.cameraEncoderRate(true, 60, 0) != 30)
            throw new AssertionError("missing live range must fall back to 30 fps encoder rate");
    }

    private static void assertClose(Float actual, float expected, String label) {
        if (actual == null || Math.abs(actual - expected) > 1e-4f)
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }

    private static void assertCloseDouble(double actual, double expected, String label) {
        if (Math.abs(actual - expected) > 1e-4)
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
}
