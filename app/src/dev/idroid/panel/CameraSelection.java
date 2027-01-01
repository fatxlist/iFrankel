// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** First usable Camera2 source for each guest lens, in Android's enumeration order. */
final class CameraSelection<T> {
    enum Request { INVENTORY, FRONT, BACK, WIDE, PREFER_WIDE }

    private final Request request;
    T front, back, wide;

    CameraSelection(Request request) { this.request = request; }

    boolean needs(boolean frontFacing, boolean hasWideZoom) {
        if (frontFacing) return front == null && (request == Request.FRONT || request == Request.INVENTORY);
        if (request == Request.FRONT) return false;
        if (request == Request.BACK) return back == null;
        if (request != Request.WIDE && back == null) return true;
        // A logical camera with sub-1x zoom need not be the first rear camera.
        return wide == null && hasWideZoom;
    }

    void add(T camera, boolean frontFacing, boolean hasWideZoom) {
        if (frontFacing) {
            if (front == null) front = camera;
        } else {
            if (back == null) back = camera;
            if (wide == null && hasWideZoom) wide = camera;
        }
    }

    boolean complete() {
        switch (request) {
            case INVENTORY: return front != null && back != null && wide != null;
            case FRONT: return front != null;
            case BACK: return back != null;
            default: return wide != null;
        }
    }

    T selected() {
        switch (request) {
            case FRONT: return front;
            case BACK: return back;
            case WIDE: return wide;
            case PREFER_WIDE: return wide != null ? wide : back;
            default: throw new IllegalStateException("inventory has no single camera");
        }
    }

    /**
     * Maps a physical telephoto subcamera's optical zoom ratio and its logical rear camera's
     * max zoom to the guest display zoom button (e.g. 5x on Pixel 10, 3x, 2x), or 0.0 when
     * the subcamera is not a telephoto lens or exceeds logical zoom support.
     */
    static double logicalTelephotoDisplayZoom(double opticalZoom, float logicalMaxZoom) {
        if (!Double.isFinite(opticalZoom) || !Float.isFinite(logicalMaxZoom)) return 0.0;
        if (opticalZoom <= 1.4 || logicalMaxZoom <= 1.4f) return 0.0;
        if (opticalZoom >= 4.1 && opticalZoom <= 5.15 && logicalMaxZoom >= 5.0f) return 5.0;
        if (opticalZoom >= 2.65 && opticalZoom <= 3.15 && logicalMaxZoom >= 3.0f) return 3.0;
        if (opticalZoom >= 1.8 && opticalZoom <= 2.15 && logicalMaxZoom >= 2.0f) return 2.0;
        return Math.min(logicalMaxZoom, Math.floor(opticalZoom * 10.0 + 0.5) / 10.0);
    }

    /**
     * Translates a guest zoom factor (>= 1x) relative to the selected Camera2 source's
     * baseline ratio (e.g., 0.6x for ultra-wide or 1.0x for main wide), clamped to the
     * camera's supported CONTROL_ZOOM_RATIO_RANGE. Returns baseZoom unchanged when no
     * guest zoom was requested, or null when hardware zoom is unavailable.
     */
    static Float effectiveZoomRatio(Float baseZoom, Float guestZoom, Float minZoom, Float maxZoom) {
        if (guestZoom == null) return baseZoom;
        if (minZoom == null || maxZoom == null || maxZoom < minZoom || maxZoom <= 0f) return baseZoom;
        if (!Float.isFinite(guestZoom) || guestZoom <= 0f) return baseZoom;
        float base = baseZoom != null && Float.isFinite(baseZoom) && baseZoom > 0f ? baseZoom : 1.0f;
        float target = base * guestZoom;
        return Math.max(minZoom, Math.min(maxZoom, target));
    }

    /**
     * Minimum guest zoom factor (relative to the source's baseline ratio) that Camera2 can
     * satisfy optically/in-hardware (e.g. ~0.556x for a logical rear camera with ultra-wide).
     * Returns 1.0f when sub-1x zoom is unavailable.
     */
    static float minGuestZoom(Float baseZoom, Float minZoom, Float maxZoom) {
        if (minZoom == null || maxZoom == null || maxZoom < minZoom || minZoom <= 0f || maxZoom <= 0f) return 1.0f;
        float base = baseZoom != null && Float.isFinite(baseZoom) && baseZoom > 0f ? baseZoom : 1.0f;
        float relativeMin = minZoom / base;
        return Float.isFinite(relativeMin) && relativeMin > 0f && relativeMin < 1.0f ? relativeMin : 1.0f;
    }

    /**
     * Maximum guest zoom factor (relative to the source's baseline ratio) that Camera2 can
     * satisfy optically/in-hardware. Returns 1.0f when Camera2 zoom is unavailable.
     */
    static float maxGuestZoom(Float baseZoom, Float minZoom, Float maxZoom) {
        if (minZoom == null || maxZoom == null || maxZoom < minZoom || maxZoom <= 0f) return 1.0f;
        float base = baseZoom != null && Float.isFinite(baseZoom) && baseZoom > 0f ? baseZoom : 1.0f;
        float relativeMax = maxZoom / base;
        return Float.isFinite(relativeMax) && relativeMax > 1.0f ? relativeMax : 1.0f;
    }

    /**
     * Maximum video frame rate to advertise to the guest for a lens: 60 when the phone has
     * headroom, the preview stream's minimum frame duration supports 60 fps (<= 17 ms), any
     * paired non-JPEG YUV still stream also supports 60 fps (<= 17 ms), and Camera2 exposes
     * an AE target FPS range with an upper bound of 60 fps; otherwise 30.
     * Pass pairedYuvStillMinFrameDurationNs = 0 when there is no separate YUV still stream
     * (e.g., preview-only or JPEG still output, which is not part of the repeating preview).
     */
    static int advertisedMaxFrameRate(boolean constrainedMemory, int[] lowers, int[] uppers,
                                      long previewMinFrameDurationNs,
                                      long pairedYuvStillMinFrameDurationNs) {
        if (constrainedMemory) return 30;
        if (previewMinFrameDurationNs <= 0 || previewMinFrameDurationNs > 17_000_000L) return 30;
        if (pairedYuvStillMinFrameDurationNs < 0 || pairedYuvStillMinFrameDurationNs > 17_000_000L) return 30;
        if (lowers == null || uppers == null || lowers.length != uppers.length) return 30;
        for (int i = 0; i < uppers.length; i++) {
            if (lowers[i] > 0 && uppers[i] >= lowers[i] && uppers[i] == 60) return 60;
        }
        return 30;
    }

    /**
     * The largest still, in pixels, that a phone with this much memory may hold for one capture.
     * 0 keeps the still at the preview's size, which is what every phone had before.
     *
     * A still larger than the preview is a second Camera2 stream paired with it, and
     * CameraLink.stillSize() records that pairing a 12 MP YUV_420_888 stream with the preview
     * makes an 8 GB phone kill the app seconds after Camera opens. So the 8 GB class stays under
     * the size that was measured to fail, and the 6 GB class the README calls the minimum keeps
     * exactly what it has today.
     */
    static long stillBudgetPixels(long totalMemory) {
        if (totalMemory <= 0) return 0;                      // unknown: unchanged
        if (totalMemory <= 7L << 30) return 0;               // 6 GB and below: unchanged
        if (totalMemory <= 9L << 30) return 8_000_000L;      // 8 GB: under the 12 MP that failed
        return 12_600_000L;                                  // 12 GB and up: 4096x3072
    }

    /** The pixels a frame actually shows once a 4:3 picture is taken from it, as CameraLink counts them. */
    static long usablePixels(int width, int height) {
        long longSide = Math.max(width, height);
        long shortSide = Math.min(width, height);
        return Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
    }

    /**
     * Returns the rear Camera2 source that supplies live frames for "Back Camera" under the
     * current Prefer Ultra Wide setting so capability advertisement matches open().
     */
    static <T> T rearCapabilitySource(boolean preferWide, T back, T wide) {
        return preferWide && wide != null ? wide : back;
    }

    /**
     * Selects the best Camera2 AE target FPS range index with upper == 60 when the guest
     * explicitly requests 60 fps (requestedMax == 60). Returns -1 for lower or intermediate
     * limits (such as 30 or 50 fps) so Camera2 never exceeds the guest's explicit maximum.
     */
    static int selectFpsRangeIndex(int[] lowers, int[] uppers, int requestedMin, int requestedMax) {
        if (requestedMax != 60) return -1;
        if (lowers == null || uppers == null || lowers.length != uppers.length) return -1;
        int minReq = requestedMin > 0 ? Math.min(requestedMin, 60) : 15;
        int best = -1;
        int bestLowerPenalty = Integer.MAX_VALUE;
        for (int i = 0; i < lowers.length; i++) {
            int lo = lowers[i], hi = uppers[i];
            if (lo <= 0 || hi < lo || hi != 60) continue;
            // Prefer an exact match on lower, else the closest lower
            // (favoring lower <= minReq so exposure can still adapt slightly if exact match is absent).
            int lowerPenalty;
            if (lo == minReq) {
                lowerPenalty = 0;
            } else if (lo < minReq) {
                lowerPenalty = (minReq - lo);
            } else {
                lowerPenalty = (lo - minReq) + 500;
            }
            if (best < 0 || lowerPenalty < bestLowerPenalty) {
                best = i;
                bestLowerPenalty = lowerPenalty;
            }
        }
        return best;
    }

    /**
     * Selects a 30 fps preview AE target FPS range index, preferring fixed [30, 30] and
     * falling back to the highest lower bound >= 24 with upper == 30, or -1 if none exists.
     */
    static int selectPreview30FpsRangeIndex(int[] lowers, int[] uppers) {
        if (lowers == null || uppers == null || lowers.length != uppers.length) return -1;
        int exact30 = -1;
        int best24 = -1;
        int best24Lower = -1;
        for (int i = 0; i < lowers.length; i++) {
            int lo = lowers[i], hi = uppers[i];
            if (lo <= 0 || hi < lo || hi != 30) continue;
            if (lo == 30) {
                exact30 = i;
                break;
            }
            if (lo >= 24 && lo > best24Lower) {
                best24 = i;
                best24Lower = lo;
            }
        }
        return exact30 >= 0 ? exact30 : best24;
    }

    /**
     * Selects the best 60 fps-capable YUV preview size index within display/1080p bounds
     * (minFrameDurationNs in (0, 17 ms], even dimensions), preferring the largest pixel area
     * and breaking ties toward 16:9 (e.g. 1920x1080 on Pixel 10 where 4:3 sizes are 30 fps only).
     */
    static int selectHighFpsPreviewSizeIndex(int[] widths, int[] heights, long[] minDurationsNs,
                                             int maxLongSide, int maxShortSide) {
        if (widths == null || heights == null || minDurationsNs == null
                || widths.length != heights.length || widths.length != minDurationsNs.length
                || maxLongSide <= 0 || maxShortSide <= 0) {
            return -1;
        }
        int best = -1;
        long bestArea = -1L;
        long bestAspectDelta = Long.MAX_VALUE;
        for (int i = 0; i < widths.length; i++) {
            int w = widths[i], h = heights[i];
            long dur = minDurationsNs[i];
            if (w <= 0 || h <= 0 || ((w | h) & 1) != 0) continue;
            if (dur <= 0L || dur > 17_000_000L) continue;
            int longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            long aspectDelta = Math.abs(longSide * 9L - shortSide * 16L);
            if (area > bestArea || (area == bestArea && aspectDelta < bestAspectDelta)) {
                best = i;
                bestArea = area;
                bestAspectDelta = aspectDelta;
            }
        }
        return best;
    }

    /**
     * Decides whether a configured Camera2 session should be reconfigured to match the currently
     * desired preview/still geometry. Prevents infinite reconfigure loops when a session had to
     * step down from the exact requested configuration, while still reconfiguring whenever the
     * guest's request (source, 60 fps mode, or target preview size) changes.
     */
    static boolean shouldReconfigureSession(boolean steppedDown, boolean requestChanged,
                                            boolean previewMatches, boolean stillMatches) {
        if (previewMatches && stillMatches) return false;
        return !steppedDown || requestChanged;
    }

    /**
     * Resolves the AVC encoder frame rate for camera recordings from capability, guest request,
     * and the live negotiated Camera2 target FPS range upper bound.
     */
    static int cameraEncoderRate(boolean supportsHighFps, int requestedMaxFps, int negotiatedFpsUpper) {
        if (supportsHighFps && requestedMaxFps == 60 && negotiatedFpsUpper >= 60) return 60;
        return 30;
    }
}
