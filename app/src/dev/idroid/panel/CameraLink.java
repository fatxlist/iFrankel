// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.util.Range;
import android.util.Rational;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;
import dev.idroid.panel.CameraSelection.Request;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final int REQUEST = 71;
    // The lens geometry fwprep accepts (tools/fwprep/camera.go). The still size is what the camera
    // profile publishes as that geometry, so a larger still would fail the next camera prepare.
    private static final int STILL_MAX_LONG_SIDE = 4096;
    private static final int STILL_MAX_SHORT_SIDE = 3072;
    private final File path;
    private volatile Activity activity;  // adopt() changes it
    private final HandlerThread thread = new HandlerThread("camera-frames", Process.THREAD_PRIORITY_DISPLAY);
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket", Process.THREAD_PRIORITY_DISPLAY);
    private final Handler sender;
    private final HandlerThread jpegThread = new HandlerThread("camera-jpeg");
    private final Handler jpegDecoder;
    private static final class FpsRequest {
        final int min, max;
        FpsRequest(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }
    private static final class Client {
        final LocalSocket socket;
        final int peerPid;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        /** The guest's "Back Telephoto Camera" (mode 12). */
        final boolean tele;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        final CameraMetering.Point point = new CameraMetering.Point();
        int bias;
        boolean scanning;
        int rotation;
        // Camera handler only. Tracks preview-only plain and flashed still captures independently.
        final CameraFlash.PreviewShotTracker previewShots = new CameraFlash.PreviewShotTracker();
        boolean retryingPreviewFlash;
        // Camera handler only. Shutters deferred during an AF scan survive pause/resume.
        final ArrayDeque<Integer> pendingStillShots = new ArrayDeque<>();
        // Camera handler only. Acquired JPEG stills still decoding or awaiting socket delivery.
        int inFlightJpegStills;
        // Incremented on camera handler when CAMERA_FRAME_TAG_STREAM_SIZES changes still dimensions;
        // read by sender to drop stale async JPEG stills queued before the geometry update.
        volatile int streamSizesGen;
        // Set by camera-peer when the guest opts in to tag-2 scene metadata packets.
        volatile boolean sceneMetaEnabled;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        Boolean sentStillJpeg;
        Float userGuestZoom;
        volatile float maxGuestZoom = -1f;
        volatile float minGuestZoom = -1f;
        // Written only by the stream's socket reader thread; read by camera handler and mode 8 encoder.
        volatile FpsRequest requestedFps;
        // Written only by camera handler after validating the live Camera2 source and preview size.
        volatile boolean supportsHighFps;
        Client(LocalSocket socket, int peerPid, boolean front, boolean wide, boolean tele) {
            this.socket = socket;
            this.peerPid = peerPid;
            this.front = front;
            this.wide = wide;
            this.tele = tele;
        }
    }

    private LocalSocket bound;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private final List<LocalSocket> zoomPeers = new ArrayList<>();
    private long zoomEpoch;
    private volatile long currentZoomEpoch;
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    private volatile OutputStream activeOutput;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Camera handler only. Counts capture-session reconfigurations within an open CameraDevice. */
    private int sessionGeneration;
    private static final int CAMERA_FRAME_TAG_STREAM_SIZES = 3;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private static final long HOT_HANDOFF_MS = 400L;
    private final Runnable retry = this::recover;
    private final Runnable deferredRelease = this::releaseCamera;
    private final TorchLink.CameraTorch torch = this::setTorch;
    private boolean torchOn; // Camera handler only
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private CameraCharacteristics cameraInfo;
    private Source activeSource;
    private boolean cameraHasAutoFocus;
    private boolean cameraHasFlash;
    private float cameraAperture = 1.8f;
    private boolean stillReaderIsJpeg;
    private boolean previewDowngraded;
    private boolean stillDowngradedToYuv;
    private boolean steppedDown;
    private String configuredRequestSourceId;
    private boolean configuredRequestHighFps;
    private Size configuredRequestPreview;
    private int reconfigureAttempts;
    private ImageReader reader;
    private Runnable closeReadyPreview;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** Baseline CONTROL_ZOOM_RATIO of the selected source (e.g., 0.6x for ultra-wide), or null for 1x. */
    private Float baseZoomRatio;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** CONTROL_AE_TARGET_FPS_RANGE for preview/video requests, or null for default. */
    private volatile android.util.Range<Integer> targetFpsRange;
    private int lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
    private int lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
    private CameraFlash.SceneMeta lastSceneMeta;
    private CameraFlash.SceneMeta lastSentSceneMeta;
    private int framesSinceSceneMeta;
    private int unstableAeFrames;
    private boolean lastKnownDarkScene;
    private boolean lastDarkCameraFront;
    private boolean afTimeoutScheduled;
    private final Runnable afCaptureTimeout = this::firePendingAfCaptures;
    private volatile Float pendingGuestZoom;
    private final Runnable applyZoomTask = this::applyPendingZoom;
    private String lastPhysicalId;
    private int activeFlashCaptureMode;
    private boolean waitingForAePrecapture;
    private boolean deferredFocusRelease;
    private long precaptureTriggerFrame = -1;
    private final Runnable aePrecaptureTimeout = this::finishAePrecapture;
    private static final long AE_PRECAPTURE_TIMEOUT_MS = 1500;
    private final Runnable previewFlashTimeout = this::recoverPreviewFlash;
    private static final long PREVIEW_FLASH_TIMEOUT_MS = 3000;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    /** The name the guest's telephoto lens has in the capabilities and the D27 profile. */
    static final String TELEPHOTO = "Back Telephoto Camera";
    private int copyRotation;

    private final CameraCaptureSession.CaptureCallback previewCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            if (s != session) return;
            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (af != null) {
                lastAfState = af;
            }
            Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
            if (ae != null) {
                lastAeState = ae;
            }
            maybeSendSceneMeta(result);
            if (waitingForAePrecapture) {
                if (precaptureTriggerFrame >= 0 && result.getFrameNumber() >= precaptureTriggerFrame
                        && ae != null && CameraFlash.isAePrecaptureDone(ae)) {
                    finishAePrecapture();
                }
                return;
            }
            if (af != null && activeFlashCaptureMode == 0) {
                Client active = activeClient;
                if (active != null && !active.pendingStillShots.isEmpty()
                        && af != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                        && af != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) {
                    firePendingAfCaptures();
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                String phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (phys != null && !phys.equals(lastPhysicalId)) {
                    lastPhysicalId = phys;
                    Log.i("iDroidCamera", "active physical camera -> " + phys
                            + (zoomRatio == null ? "" : " (zoom " + zoomRatio + ")"));
                }
            }
        }
    };

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();  // only here: as this link closes, the next one's may be there
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        LocalServerSocket server = null;
        CameraManager manager = null;
        boolean availabilityRegistered = false;
        try {
            socket.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
            server = new LocalServerSocket(socket.getFileDescriptor());
            bound = socket;
            thread.start();
            handler = new Handler(thread.getLooper());
            manager = activity.getSystemService(CameraManager.class);
            if (manager != null) {
                manager.registerAvailabilityCallback(availability, handler);
                availabilityRegistered = true;
            }
            socketThread.start();
            sender = new Handler(socketThread.getLooper());
            jpegThread.start();
            jpegDecoder = new Handler(jpegThread.getLooper());
            final LocalServerSocket listener = server;
            new Thread(() -> serve(socket, listener), "camera-link").start();
        } catch (IOException | RuntimeException e) {
            bound = null;
            if (availabilityRegistered && manager != null) {
                try { manager.unregisterAvailabilityCallback(availability); } catch (RuntimeException ignored) {}
            }
            if (thread.isAlive()) thread.quitSafely();
            if (socketThread.isAlive()) socketThread.quitSafely();
            if (jpegThread.isAlive()) jpegThread.quitSafely();
            if (server != null) try { server.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private static final int ACCEPT_RETRIES = 3;
    private static final long ACCEPT_RETRY_MS = 100;

    private void serve(LocalSocket socket, LocalServerSocket server) {
        int failures = 0;
        try {
            while (!closed) {
                LocalSocket peer;
                try {
                    peer = server.accept();
                    failures = 0;
                } catch (IOException e) {
                    if (closed) break;
                    if (++failures > ACCEPT_RETRIES) {
                        Log.w("iDroidCamera", "Capture listener closed", e);
                        break;
                    }
                    Log.w("iDroidCamera", "Capture accept failed, retrying", e);
                    synchronized (this) {
                        if (closed) break;
                        try { wait(ACCEPT_RETRY_MS); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    continue;
                }
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            }
        } finally {
            synchronized (this) {
                if (bound == socket) bound = null;
            }
            try { server.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            android.net.Credentials creds = socket.getPeerCredentials();
            if (creds.getUid() != android.os.Process.myUid()) return;
            int peerPid = creds.getPid();
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == VideoEncoderLink.MODE_CAMERA_AVC
                    || mode == VideoEncoderLink.MODE_SCREEN_HEVC
                    || mode == VideoEncoderLink.MODE_CARPLAY_AVC) {
                int cameraRate = 30;
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                    // Mode 8 is shared by cameracaptured and airplayd's ftvc display encoder;
                    // apply the camera's 60 fps rate only to encoder connections from the same
                    // process that owns a live 60 fps-capable camera stream.
                    if (mode == VideoEncoderLink.MODE_CAMERA_AVC && !paused && current != null
                            && current.peerPid == peerPid) {
                        FpsRequest req = current.requestedFps;
                        android.util.Range<Integer> liveRange = targetFpsRange;
                        cameraRate = CameraSelection.cameraEncoderRate(
                                current.supportsHighFps,
                                req != null ? req.max : 0,
                                liveRange != null ? liveRange.getUpper() : 0);
                    }
                }
                try { VideoEncoderLink.serve(socket, mode, cameraRate); }
                finally {
                    synchronized (this) { encoders.remove(socket); }
                }
                return;
            }
            if (mode == 10) {
                // Rear zoom channel from /dev/idroid-camera-zoom:
                //   host -> guest handshake: float32 LE maxGuestZoom, float32 LE minGuestZoom
                //                            (1.0f, 1.0f if unavailable)
                //   guest -> host commands:  [1, float32 LE guestZoom]
                final Client owner;
                final long peerEpoch;
                synchronized (this) {
                    if (closed) return;
                    owner = current;
                    peerEpoch = zoomEpoch;
                    if (owner == null || owner.front) {
                        // Do not advertise hardware zoom or accept commands before a rear stream
                        // exists; closing the socket prompts the guest to renegotiate once ready.
                        byte[] unavailable = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                                .putFloat(1.0f).putFloat(1.0f).array();
                        socket.getOutputStream().write(unavailable);
                        return;
                    }
                    zoomPeers.add(socket);
                }
                try {
                    float maxZoom = rearMaxGuestZoom(owner);
                    float minZoom = rearMinGuestZoom(owner);
                    if (peerEpoch != currentZoomEpoch) return;
                    byte[] handshake = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                            .putFloat(maxZoom).putFloat(minZoom).array();
                    socket.getOutputStream().write(handshake);
                    socket.setSoTimeout(0);
                    int tag;
                    while ((tag = in.read()) == 1) {
                        byte[] raw = new byte[4];
                        if (!readFully(in, raw)) break;
                        float zoom = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getFloat();
                        if (Float.isFinite(zoom) && zoom > 0f) setZoomRatio(zoom, peerEpoch);
                    }
                } finally {
                    synchronized (this) { zoomPeers.remove(socket); }
                }
                return;
            }
            if (mode != 5 && mode != 6 && mode != 7 && mode != 12) return;
            socket.setSoTimeout(0);
            try { socket.setSendBufferSize(256 * 1024); } catch (IOException ignored) {}
            client = new Client(socket, peerPid, mode == 7, mode == 6, mode == 12);
            Client previous;
            List<LocalSocket> staleZoomPeers = null;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
                currentZoomEpoch = ++zoomEpoch;
                pendingGuestZoom = null;
                if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
            }
            if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
            if (previous != null) {
                // Keep a logical rear session warm for hot handoff when switching rear lenses.
                if (!paused && !closed && !previous.front && !client.front) {
                    handler.post(() -> detachForHandoff(previous));
                } else {
                    handler.post(() -> releaseCameraIf(previous));
                }
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            DataInputStream commands = new DataInputStream(in);
            for (;;) {
                int command = commands.read();
                if (CameraFlash.isStillCommand(command)) {
                    final int flashMode = command;
                    handler.post(() -> captureStill(active, flashMode));
                } else if (command == CameraFlash.CMD_ENABLE_SCENE_META) {
                    active.sceneMetaEnabled = true;
                    handler.post(() -> {
                        if (activeClient == active) lastSentSceneMeta = null;
                    });
                } else if (command == CameraFlash.CMD_TARGET_FPS) {
                    int minFps = commands.readUnsignedByte(), maxFps = commands.readUnsignedByte();
                    active.requestedFps = new FpsRequest(minFps, maxFps);
                    handler.post(() -> applyTargetFps(active));
                } else if (command >= 128) {
                    int width = commands.readUnsignedShort(), height = commands.readUnsignedShort();
                    handler.post(() -> meter(active, command, width, height));
                } else if (command == CameraMetering.CLEAR_POINT || command >= 64)
                    handler.post(() -> meter(active, command, 0, 0));
                else break;
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                List<LocalSocket> staleZoomPeers = null;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) {
                        current = null;
                        currentZoomEpoch = ++zoomEpoch;
                        pendingGuestZoom = null;
                        if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
                    }
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
                if (wasCurrent) {
                    if (!paused && !closed && !finishing.front) {
                        handler.post(() -> detachForHandoff(finishing));
                    } else {
                        handler.post(() -> releaseCameraIf(finishing));
                    }
                }
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        if (closed || paused || current != client || !granted()) return;
        handler.removeCallbacks(deferredRelease);
        lost = false;
        handler.removeCallbacks(retry);
        if (client.front != lastDarkCameraFront) {
            lastKnownDarkScene = false;
            lastDarkCameraFront = client.front;
        }
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { releaseCamera(); disconnect(client.socket); return; }
        try {
            Source source = resolveSource(activity, manager, client);
            if (source != null) {
                CameraCharacteristics info = source.info;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                Size newStill = client.sentStill != null ? client.sentStill : source.still;
                Size newPreview = desiredPreviewSize(client, source);
                if (newPreview == null) newPreview = newStill;
                boolean wantStill = !wantsHighFpsSession(client, source) && !newStill.equals(newPreview);
                boolean canHotHandoff = camera != null && session != null && reader != null
                        && !client.front && activeFlashCaptureMode == 0
                        && source.id.equals(camera.getId())
                        && newPreview != null
                        && newPreview.equals(new Size(reader.getWidth(), reader.getHeight()))
                        && wantStill == (stillReader != null)
                        && (stillReader == null
                            || newStill.equals(new Size(stillReader.getWidth(), stillReader.getHeight())))
                        && (client.sentStillJpeg == null || stillReader == null
                            || client.sentStillJpeg == stillReaderIsJpeg)
                        && softwareRotation == copyRotation
                        && (rotation == null ? cameraRotation == null : rotation.equals(cameraRotation));
                if (canHotHandoff) {
                    if (activeClient != null && activeClient != client) {
                        detachForHandoff(activeClient);
                        handler.removeCallbacks(deferredRelease);
                    }
                    resetZoomPeers();
                    client.rotation = degrees;
                    client.minGuestZoom = sourceMinGuestZoom(source);
                    client.maxGuestZoom = sourceMaxGuestZoom(source);
                    Size previewSz = new Size(reader.getWidth(), reader.getHeight());
                    client.supportsHighFps = advertisedMaxFrameRate(activity, source) >= 60;
                    client.sceneMetaEnabled = false;
                    OutputStream out;
                    try {
                        out = client.socket.getOutputStream();
                        if (client.sentPreview == null) {
                            ImageReader still = stillReader != null ? stillReader : reader;
                            boolean swap = copyRotation == 90 || copyRotation == 270;
                            ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                            for (ImageReader src : new ImageReader[]{reader, still})
                                dimensions.putInt(swap ? src.getHeight() : src.getWidth())
                                          .putInt(swap ? src.getWidth() : src.getHeight());
                            out.write(dimensions.array());
                            client.sentCameraId = camera.getId();
                            client.sentPreview = previewSz;
                            client.sentStill = new Size(still.getWidth(), still.getHeight());
                            if (stillReader != null) {
                                client.sentStillJpeg = stillReaderIsJpeg;
                            }
                        }
                    } catch (IOException e) {
                        disconnect(client.socket);
                        handler.removeCallbacks(deferredRelease);
                        handler.postDelayed(deferredRelease, HOT_HANDOFF_MS);
                        return;
                    }
                    cameraInfo = info;
                    activeSource = source;
                    Float minFocus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    cameraHasAutoFocus = minFocus != null && minFocus > 0f;
                    cameraHasFlash = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
                    float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                    cameraAperture = (apertures != null && apertures.length > 0 && apertures[0] > 0f)
                            ? apertures[0] : 1.8f;
                    baseZoomRatio = source.zoom;
                    pendingGuestZoom = null;
                    client.userGuestZoom = null;
                    zoomRatio = resolveZoom(info, baseZoomRatio, null);
                    targetFpsRange = resolveFpsRange(cameraInfo, newPreview,
                            stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null,
                            stillReaderIsJpeg, client.requestedFps);
                    lastSentSceneMeta = null;
                    framesSinceSceneMeta = 0;
                    activeClient = client;
                    activeOutput = out;
                    torchOn = TorchLink.cameraConfigured(camera.getId(), !client.front && cameraHasFlash, torch);
                    try {
                        session.setRepeatingRequest(
                                request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), true),
                                previewCallback, handler);
                        TorchLink.cameraTorchSet(torch, torchOn);
                        Log.i("iDroidCamera", "Camera2 " + camera.getId() + " hot handoff -> mode="
                                + (client.wide ? 6 : client.tele ? 12 : 5) + " zoom=" + zoomRatio);
                        if (!client.pendingStillShots.isEmpty()) {
                            drainDeferredStillShots(client);
                        }
                        return;
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.w("iDroidCamera", "Hot handoff failed, reopening camera", e);
                    }
                }
                releaseCamera();
                final int opened = generation;
                activeClient = client;
                boolean hasFlash = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
                TorchLink.cameraOpening(source.id, !client.front && hasFlash, torch);
                manager.openCamera(source.id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        client.rotation = degrees;
                        cameraInfo = info;
                        activeSource = source;
                        client.supportsHighFps = advertisedMaxFrameRate(activity, source) >= 60;
                        Float minFocus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                        cameraHasAutoFocus = minFocus != null && minFocus > 0f;
                        cameraHasFlash = hasFlash;
                        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                        cameraAperture = (apertures != null && apertures.length > 0 && apertures[0] > 0f)
                                ? apertures[0] : 1.8f;
                        cameraRotation = rotation;
                        baseZoomRatio = source.zoom;
                        if (!client.front) {
                            float maxGuest = sourceMaxGuestZoom(source);
                            float minGuest = sourceMinGuestZoom(source);
                            float prevMax = client.maxGuestZoom;
                            float prevMin = client.minGuestZoom;
                            client.maxGuestZoom = maxGuest;
                            client.minGuestZoom = minGuest;
                            if ((prevMax > 0f && Math.abs(prevMax - maxGuest) > 0.01f)
                                    || (prevMin > 0f && Math.abs(prevMin - minGuest) > 0.01f))
                                resetZoomPeers();
                        }
                        Float guestZoom = !client.front ? pendingGuestZoom : null;
                        if (guestZoom == null && !client.front) guestZoom = client.userGuestZoom;
                        zoomRatio = resolveZoom(info, baseZoomRatio, guestZoom);
                        if (guestZoom != null && zoomRatio != null) client.userGuestZoom = guestZoom;
                        targetFpsRange = null;
                        copyRotation = softwareRotation;
                        startPreview(client, source);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (opened != generation) { device.close(); return; }
                        if (camera == device || camera == null) releaseCamera();
                        if (camera != device) device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device || camera == null) releaseCamera();
                        if (camera != device) device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
            releaseCamera();
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            releaseCamera();
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size[] jpegSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
    }

    private static boolean supportsSize(Size[] sizes, Size wanted) {
        if (sizes == null || wanted == null) return false;
        for (Size s : sizes) if (s.equals(wanted)) return true;
        return false;
    }

    private static Size previewSize(Context context, Size[] sizes) {
        return displayPreviewSize(context, sizes);
    }

    private static Size displayBounds(Context context) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        return new Size(Math.min(1920, Math.max(w, h)), Math.min(1080, Math.min(w, h)));
    }

    private static Size displayPreviewSize(Context context, Size[] sizes) {
        Size bounds = displayBounds(context);
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, bounds.getWidth(), bounds.getHeight());
    }

    private static Size highFpsPreviewSize(Context context, CameraCharacteristics info, Size[] sizes) {
        if (constrainedMemory(context) || info == null || sizes == null || sizes.length == 0) return null;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        boolean has60 = false;
        for (android.util.Range<Integer> r : ranges) {
            if (r != null && r.getLower() > 0 && r.getUpper() >= r.getLower() && r.getUpper() == 60) {
                has60 = true;
                break;
            }
        }
        if (!has60) return null;
        StreamConfigurationMap map =
                info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return null;
        int[] widths = new int[sizes.length];
        int[] heights = new int[sizes.length];
        long[] minDurs = new long[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            widths[i] = sizes[i].getWidth();
            heights[i] = sizes[i].getHeight();
            minDurs[i] = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, sizes[i]);
        }
        Size bounds = displayBounds(context);
        int idx = CameraSelection.selectHighFpsPreviewSizeIndex(
                widths, heights, minDurs, bounds.getWidth(), bounds.getHeight());
        return idx >= 0 ? sizes[idx] : null;
    }

    private boolean wantsHighFpsSession(Client client, Source source) {
        return client != null && client.requestedFps != null && client.requestedFps.max == 60
                && source != null && highFpsPreviewSize(activity, source.info, source.sizes) != null;
    }

    private Size desiredPreviewSize(Client client, Source source) {
        if (source == null) return null;
        if (wantsHighFpsSession(client, source)) {
            return highFpsPreviewSize(activity, source.info, source.sizes);
        }
        return previewSize(activity, source.sizes);
    }

    private static boolean constrainedMemory(Context context) {
        long total = totalMemory(context);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return total > 0 && total <= 9L * 1024 * 1024 * 1024;
    }

    private static long totalMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return 0;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        return info.totalMem;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        Size preview = previewSize(context, sizes);
        Size larger = largerStill(context, info, sizes, preview);
        if (larger != null) return larger;
        // Nothing better qualifies, so this is exactly what the method returned before and no phone
        // loses the still it has today. On 8 GB phones pairing a 12 MP YUV_420_888 burst stream with
        // the preview spikes Android's camera HAL (DMA-BUF/ISP rings), ImageReader and the guest's
        // pixel-buffer pools by hundreds of megabytes and triggers LMK seconds after Camera opens,
        // which is why that class keeps the preview's own stream.
        if (constrainedMemory(context)) {
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return preview;
    }

    /**
     * The largest still the device offers that is worth having over the preview: a real gain in
     * usable pixels, inside this phone's memory budget, inside the geometry the camera profile can
     * publish, and no cost to the session's frame rate. Null when the preview's own size is the best
     * this phone can do, which leaves stillSize() on the answer it gave before this change.
     */
    private static Size largerStill(Context context, CameraCharacteristics info, Size[] sizes, Size preview) {
        if (preview == null || sizes == null || info == null) return null;
        long budget = CameraSelection.stillBudgetPixels(totalMemory(context));
        if (budget <= 0) return null;
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return null;
        // A larger number on its own is not worth the memory: ask for twice the pixels the preview
        // actually shows once a 4:3 frame is taken from it.
        long wanted = usablePixels(preview) * 2;
        int base = advertisedMaxFrameRate(context, info, preview, null, false);
        Size best = null;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            if (w <= preview.getWidth() && h <= preview.getHeight()) continue;
            if (((w | h) & 1) != 0 || (long) w * h > budget) continue;
            // The still size is what the camera profile publishes as the lens geometry, and fwprep
            // refuses a lens larger than this (tools/fwprep/camera.go), so a still past it would
            // fail the next camera prepare rather than take a bigger photo.
            if (Math.max(w, h) > STILL_MAX_LONG_SIDE || Math.min(w, h) > STILL_MAX_SHORT_SIDE) continue;
            if (usablePixels(size) < wanted) continue;
            // A JPEG still costs the session nothing. A paired YUV still is part of the repeating
            // request: it has to sustain 30 fps itself and must not lower the rate the preview alone
            // reaches.
            if (!supportsSize(jpegSizes(info), size)
                    && (map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size) > 33_333_333L
                        || advertisedMaxFrameRate(context, info, preview, size, false) < base)) continue;
            if (best == null || usablePixels(size) > usablePixels(best)) best = size;
        }
        return best;
    }

    /** The pixels a still shows once a 4:3 frame is taken from it. */
    private static long usablePixels(Size size) {
        return CameraSelection.usablePixels(size.getWidth(), size.getHeight());
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = CameraSelection.usablePixels(w, h);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null || range.getLower() >= 0.95f) return null;
        return range.getLower();
    }

    private static final class Source {
        final String id;
        final CameraCharacteristics info;
        final Size[] sizes;
        final Size still;
        final Float zoom;

        Source(String id, CameraCharacteristics info, Size[] sizes, Size still, Float zoom) {
            this.id = id;
            this.info = info;
            this.sizes = sizes;
            this.still = still;
            this.zoom = zoom;
        }
    }

    // Use the same selection for fwprep's inventory and the live stream. At open, stop
    // on the requested lens. Keep the first rear source as fallback for a stale preference.
    private static CameraSelection<Source> sources(Context context, CameraManager manager,
            Request request, String fixedId) throws CameraAccessException {
        CameraSelection<Source> cameras = new CameraSelection<>(request);
        for (String id : manager.getCameraIdList()) {
            // A resumed connection cannot renegotiate sizes if a preference changed while away.
            if (fixedId != null && !fixedId.equals(id)) continue;
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                // This ID disappeared after getCameraIdList(). Keep any rear fallback
                // and check the remaining IDs for the requested lens.
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            boolean front = facing == CameraCharacteristics.LENS_FACING_FRONT;
            Float zoom = !front && request != Request.BACK && request != Request.FRONT ? widestZoom(info) : null;
            if (!cameras.needs(front, zoom != null)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            cameras.add(new Source(id, info, sizes, still, zoom), front, zoom != null);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        CameraSelection<Source> cameras = sources(context, manager, Request.INVENTORY, null);
        boolean preferWide = Device.current(context) == Device.PHONE
                && context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
        Source backFpsSource = CameraSelection.rearCapabilitySource(preferWide, cameras.back, cameras.wide);
        if (cameras.front != null) lenses.put("Front Camera", lens(context, cameras.front, cameras.front));
        if (cameras.back != null) {
            JSONObject back = lens(context, cameras.back, backFpsSource);
            back.put("DisplayZoom", 1.0);
            lenses.put("Back Camera", back);
        }
        if (!noUltraWide && cameras.wide != null) {
            CameraCharacteristics info = cameras.wide.info;
            Size still = cameras.wide.still;
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Float zoom = cameras.wide.zoom;
            // The logical camera's stream at its widest zoom: its size, and a focal length
            // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
            // own where Camera2 names it (the widest of the physical cameras), else left out
            // rather than taken from the wide lens.
            JSONObject wide = new JSONObject();
            wide.put("width", still.getWidth()).put("height", still.getHeight());
            int maxFps = advertisedMaxFrameRate(context, cameras.wide);
            if (maxFps > 30) wide.put("maxFrameRate", maxFps);
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            wide.put("DisplayZoom", (double) zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                double uPixelSize = uPhysical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                        uPhysical.getWidth(), uPhysical.getHeight(), still.getWidth(), still.getHeight());
                if (uPixelSize > 0.0) wide.put("PixelSize", uPixelSize);
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        }
        TelephotoCandidate tele = findTelephoto(context, manager, cameras, null);
        if (tele != null) {
            if (tele.logical) {
                Source logical = tele.source;
                Size still = logical.still;
                JSONObject obj = new JSONObject();
                obj.put("width", still.getWidth()).put("height", still.getHeight());
                int maxFps = advertisedMaxFrameRate(context, logical);
                if (maxFps > 30) obj.put("maxFrameRate", maxFps);
                float[] logicalFocal = logical.info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (logicalFocal != null && logicalFocal.length > 0)
                    obj.put("FocalLength", logicalFocal[0] * tele.displayZoom);
                obj.put("DisplayZoom", tele.displayZoom);
                obj.put("OpticalZoom", tele.opticalZoom);
                CameraCharacteristics phys = tele.sensor;
                if (phys != null) {
                    float[] tApertures = phys.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                    SizeF tPhysical = phys.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                    Float tFocus = phys.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    double tPixelSize = tPhysical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                            tPhysical.getWidth(), tPhysical.getHeight(), still.getWidth(), still.getHeight());
                    if (tPixelSize > 0.0) obj.put("PixelSize", tPixelSize);
                    if (tApertures != null && tApertures.length > 0) obj.put("LensFNumber", tApertures[0]);
                    if (tFocus != null) obj.put("hasAutoFocus", tFocus > 0);
                }
                lenses.put(TELEPHOTO, obj);
            } else {
                JSONObject obj = lens(context, tele.source, tele.source);
                obj.put("DisplayZoom", tele.displayZoom);
                obj.put("OpticalZoom", tele.opticalZoom);
                lenses.put(TELEPHOTO, obj);
            }
        }
        return lenses;
    }

    private static final class TelephotoCandidate {
        final Source source;
        final CameraCharacteristics sensor;
        final double displayZoom;
        final double opticalZoom;
        final boolean logical;

        TelephotoCandidate(Source source, CameraCharacteristics sensor,
                           double displayZoom, double opticalZoom, boolean logical) {
            this.source = source;
            this.sensor = sensor;
            this.displayZoom = displayZoom;
            this.opticalZoom = opticalZoom;
            this.logical = logical;
        }
    }

    private static double sensorDiagonal(CameraCharacteristics info) {
        if (info == null) return 0.0;
        SizeF phys = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (phys == null) return 0.0;
        double w = phys.getWidth(), h = phys.getHeight();
        if (!Double.isFinite(w) || !Double.isFinite(h) || w <= 0.0 || h <= 0.0) return 0.0;
        return Math.hypot(w, h);
    }

    private static double focalPerDiag(CameraCharacteristics info) {
        if (info == null) return 0.0;
        float[] f = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        double diag = sensorDiagonal(info);
        if (f == null || f.length == 0 || !Float.isFinite(f[0]) || f[0] <= 0f || diag <= 0.0) return 0.0;
        return f[0] / diag;
    }

    private static double wideReferenceRatio(CameraManager manager, CameraSelection<Source> cameras,
                                             Source logical) {
        double ref = cameras.back != null ? focalPerDiag(cameras.back.info) : 0.0;
        if (ref > 0.0) return ref;
        double logicalRef = logical != null ? focalPerDiag(logical.info) : 0.0;
        if (logical != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            double best = 0.0;
            double bestDist = Double.MAX_VALUE;
            double target = logicalRef > 0.0 ? logicalRef : (26.0 / 43.2666);
            for (String physId : logical.info.getPhysicalCameraIds()) {
                try {
                    CameraCharacteristics c = manager.getCameraCharacteristics(physId);
                    double r = focalPerDiag(c);
                    if (r <= 0.0) continue;
                    double dist = Math.abs(r / target - 1.0);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = r;
                    }
                } catch (CameraAccessException | IllegalArgumentException ignored) {}
            }
            if (best > 0.0) return best;
        }
        return logicalRef;
    }

    private static TelephotoCandidate findTelephoto(Context context, CameraManager manager,
            CameraSelection<Source> cameras, String fixedId) throws CameraAccessException {
        Source logical = cameras.wide != null ? cameras.wide : cameras.back;
        double wideRef = wideReferenceRatio(manager, cameras, logical);
        if (wideRef <= 0.0) return null;

        // 1. Prefer a telephoto physical subcamera exposed through the logical rear camera.
        if (logical != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && (fixedId == null || fixedId.equals(logical.id))) {
            Range<Float> zRange = logical.info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            float logicalMaxZoom = (zRange != null && zRange.getUpper() != null) ? zRange.getUpper() : 0f;
            if (logicalMaxZoom > 1.4f) {
                CameraCharacteristics bestPhys = null;
                double bestOptical = 1.4;
                double bestDisplay = 0.0;
                for (String physId : logical.info.getPhysicalCameraIds()) {
                    try {
                        CameraCharacteristics phys = manager.getCameraCharacteristics(physId);
                        double ratio = focalPerDiag(phys);
                        if (ratio <= 0.0) continue;
                        double optical = ratio / wideRef;
                        if (optical <= bestOptical) continue;
                        double display = CameraSelection.logicalTelephotoDisplayZoom(optical, logicalMaxZoom);
                        if (display > 0.0) {
                            bestOptical = optical;
                            bestDisplay = display;
                            bestPhys = phys;
                        }
                    } catch (CameraAccessException | IllegalArgumentException ignored) {}
                }
                if (bestPhys != null) {
                    Source logicalTele = new Source(logical.id, logical.info, logical.sizes,
                            logical.still, (float) bestDisplay);
                    return new TelephotoCandidate(logicalTele, bestPhys, bestDisplay, bestOptical, true);
                }
            }
        }

        // 2. Fallback: standalone enumerated rear camera with optical > 1.4 (no blocking open probe).
        Source bestStandalone = null;
        double bestStandaloneOptical = 1.4;
        for (String id : manager.getCameraIdList()) {
            if (fixedId != null && !fixedId.equals(id)) continue;
            if (logical != null && id.equals(logical.id)) continue;
            if (cameras.back != null && id.equals(cameras.back.id)) continue;
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            double ratio = focalPerDiag(info);
            if (ratio <= 0.0) continue;
            double optical = ratio / wideRef;
            if (optical <= bestStandaloneOptical) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            bestStandaloneOptical = optical;
            bestStandalone = new Source(id, info, sizes, still, null);
        }
        if (bestStandalone != null) {
            double displayZoom = Math.floor(bestStandaloneOptical * 10.0 + 1e-4) / 10.0;
            return new TelephotoCandidate(bestStandalone, bestStandalone.info,
                    displayZoom, bestStandaloneOptical, false);
        }
        return null;
    }

    private static Source resolveSource(Context context, CameraManager manager, Client client)
            throws CameraAccessException {
        if (client == null) return null;
        if (client.front) {
            return sources(context, manager, Request.FRONT, client.sentCameraId).selected();
        }
        if (client.tele) {
            CameraSelection<Source> inv = sources(context, manager, Request.INVENTORY, null);
            TelephotoCandidate tele = findTelephoto(context, manager, inv, client.sentCameraId);
            return tele != null ? tele.source : null;
        }
        boolean preferWide = Device.current(context) == Device.PHONE
                && context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
        if (client.wide || preferWide) {
            Request req = client.wide ? Request.WIDE : Request.PREFER_WIDE;
            return sources(context, manager, req, client.sentCameraId).selected();
        }
        // mode == 5 (Back Camera, !preferWide): prefer the logical rear camera with baseZoomRatio = 1.0f
        // when available so modes 5, 6, and 12 share the same cameraId for hot handoff and full zoom range.
        CameraSelection<Source> rear = sources(context, manager, Request.PREFER_WIDE, client.sentCameraId);
        if (rear.wide != null) {
            return new Source(rear.wide.id, rear.wide.info, rear.wide.sizes, rear.wide.still, 1.0f);
        }
        return rear.back;
    }

    private static JSONObject lens(Context context, Source source, Source fpsSource) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        int maxFps = advertisedMaxFrameRate(context, fpsSource);
        if (maxFps > 30) lens.put("maxFrameRate", maxFps);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        double pixelSize = physical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                physical.getWidth(), physical.getHeight(), still.getWidth(), still.getHeight());
        if (pixelSize > 0.0) lens.put("PixelSize", pixelSize);
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        return lens;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private void meter(Client client, int command, int width, int height) {
        if (current != client) return;
        boolean clear = command == CameraMetering.CLEAR_POINT;
        if (clear || command >= 128) {
            if (!clear && (width == 0 || height == 0)) return;
            client.point.update(command, width, height);
        } else client.bias = command;
        if (activeClient != client || session == null || activeFlashCaptureMode != 0) return;
        if (clear && client.scanning) {
            handler.removeCallbacks(releaseFocus);
            releaseFocus.run();
            return;
        }
        try {
            repeatPreview(client, command >= 128);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot update metering", e);
        }
    }

    // Cancel in AUTO before rebuilding the repeating request with the
    // template's normal AF mode. A session close discards the pending release.
    private final Runnable releaseFocus = () -> {
        if (activeClient == null || session == null) return;
        if (activeFlashCaptureMode != 0) {
            deferredFocusRelease = true;
            return;
        }
        try {
            try {
                triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            } finally {
                activeClient.scanning = false;
                repeatPreview(activeClient, false);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot release focus", e);
        }
    };

    private void triggerFocus(int action) throws CameraAccessException {
        CaptureRequest.Builder builder = requestBuilder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action);
        session.capture(builder.build(), null, handler);
    }

    private void repeatPreview(Client client, boolean focus) throws CameraAccessException {
        // Continuous START may lock the old distance. Without AUTO, leave
        // the advertised template mode running with the new regions.
        boolean scan = focus && supported(cameraInfo.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))
                && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                                CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (scan) {
            handler.removeCallbacks(releaseFocus);
            client.scanning = true;
            handler.postDelayed(releaseFocus, 3000);
        }
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        session.setRepeatingRequest(preview, previewCallback, handler);
        if (scan) {
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_START);
        }
    }

    private static boolean supported(Integer count) { return count != null && count > 0; }

    private void applyMetering(Client client, CaptureRequest.Builder builder) {
        CameraCharacteristics info = cameraInfo;
        if (client.bias != 0) {
            Range<Integer> range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (range != null && step != null && step.floatValue() > 0)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        range.clamp(Math.round((client.bias - 96) / (6 * step.floatValue()))));
        }
        // CANCEL must still use AUTO after the point has been cleared.
        if (client.scanning) builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (!client.point.hasPoint()) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.isEmpty()) return;
        boolean swap = copyRotation == 90 || copyRotation == 270;
        CameraMetering box = new CameraMetering(sensor.width(), sensor.height(),
                swap ? reader.getHeight() : reader.getWidth(), swap ? reader.getWidth() : reader.getHeight(),
                client.point.cropWidth, client.point.cropHeight, client.rotation, client.point.command);
        MeteringRectangle[] regions = {new MeteringRectangle(sensor.left + box.left, sensor.top + box.top,
                box.size, box.size, MeteringRectangle.METERING_WEIGHT_MAX)};
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE)))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
        }
    }

    private static boolean supportsMode(CameraCharacteristics info, CameraCharacteristics.Key<int[]> key, int wanted) {
        return info != null && CameraMetering.hasMode(info.get(key), wanted);
    }

    private static boolean hasLongMode(long[] values, long wanted) {
        if (values == null) return false;
        for (long v : values) if (v == wanted) return true;
        return false;
    }

    private static boolean supportsRequestKey(CameraCharacteristics info, CaptureRequest.Key<?> key) {
        if (info == null || key == null) return false;
        List<CaptureRequest.Key<?>> keys = info.getAvailableCaptureRequestKeys();
        return keys != null && keys.contains(key);
    }

    private static Float resolveZoom(CameraCharacteristics info, Float baseZoom, Float guestZoom) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || info == null) return baseZoom;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return baseZoom;
        return CameraSelection.effectiveZoomRatio(baseZoom, guestZoom, range.getLower(), range.getUpper());
    }

    private static float sourceMinGuestZoom(Source source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || source == null || source.info == null)
            return 1.0f;
        android.util.Range<Float> range = source.info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return 1.0f;
        return CameraSelection.minGuestZoom(source.zoom, range.getLower(), range.getUpper());
    }

    private static float sourceMaxGuestZoom(Source source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || source == null || source.info == null)
            return 1.0f;
        android.util.Range<Float> range = source.info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return 1.0f;
        return CameraSelection.maxGuestZoom(source.zoom, range.getLower(), range.getUpper());
    }

    private float rearMinGuestZoom(Client owner) {
        if (owner != null && !owner.front && owner.minGuestZoom > 0f) return owner.minGuestZoom;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1.0f;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) return 1.0f;
        try {
            Source source = owner != null && !owner.front
                    ? resolveSource(activity, manager, owner)
                    : sources(activity, manager, Request.BACK, null).selected();
            float min = sourceMinGuestZoom(source);
            if (owner != null && !owner.front && owner.minGuestZoom <= 0f) owner.minGuestZoom = min;
            return min;
        } catch (CameraAccessException | SecurityException e) {
            return 1.0f;
        }
    }

    private float rearMaxGuestZoom(Client owner) {
        if (owner != null && !owner.front && owner.maxGuestZoom > 0f) return owner.maxGuestZoom;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1.0f;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) return 1.0f;
        try {
            Source source = owner != null && !owner.front
                    ? resolveSource(activity, manager, owner)
                    : sources(activity, manager, Request.BACK, null).selected();
            float max = sourceMaxGuestZoom(source);
            if (owner != null && !owner.front && owner.maxGuestZoom <= 0f) owner.maxGuestZoom = max;
            return max;
        } catch (CameraAccessException | SecurityException e) {
            return 1.0f;
        }
    }

    private void resetZoomPeers() {
        List<LocalSocket> toClose;
        synchronized (this) {
            if (zoomPeers.isEmpty()) return;
            currentZoomEpoch = ++zoomEpoch;
            toClose = new ArrayList<>(zoomPeers);
        }
        for (LocalSocket zoomPeer : toClose) disconnect(zoomPeer);
    }

    private void setZoomRatio(float targetZoom, long peerEpoch) {
        synchronized (this) {
            if (closed || peerEpoch != zoomEpoch) return;
            pendingGuestZoom = targetZoom;
        }
        handler.removeCallbacks(applyZoomTask);
        handler.post(applyZoomTask);
    }

    private void applyPendingZoom() {
        Float requested = pendingGuestZoom;
        Client client = activeClient;
        if (requested == null || closed || paused || session == null || camera == null
                || reader == null || client == null || client != current || client.front) return;
        Float target = resolveZoom(cameraInfo, baseZoomRatio, requested);
        if (target == null) return;
        if (zoomRatio != null && Math.abs(zoomRatio - target) < 0.005f) return;
        zoomRatio = target;
        if (activeFlashCaptureMode != 0) {
            client.userGuestZoom = requested;
            return;
        }
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), true),
                    previewCallback, handler);
            client.userGuestZoom = requested;
        } catch (CameraAccessException | IllegalStateException e) {
            client.userGuestZoom = requested;
            Log.w("iDroidCamera", "Failed to apply zoom " + target + ", recovering", e);
            releaseCamera();
            lose();
        }
    }

    private static int advertisedMaxFrameRate(Context context, Source source) {
        if (source == null || source.info == null) return 30;
        Size preview = previewSize(context, source.sizes);
        if (preview == null) preview = source.still;
        Size still = source.still;
        boolean separateStill = still != null && !still.equals(preview);
        boolean stillIsJpeg = separateStill && supportsSize(jpegSizes(source.info), still);
        int rate = advertisedMaxFrameRate(context, source.info, preview, separateStill ? still : null, stillIsJpeg);
        if (rate < 60 && highFpsPreviewSize(context, source.info, source.sizes) != null) return 60;
        return rate;
    }

    private static int advertisedMaxFrameRate(Context context, CameraCharacteristics info,
                                              Size preview, Size still, boolean stillIsJpeg) {
        if (info == null || preview == null) return 30;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return 30;
        StreamConfigurationMap map =
                info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return 30;
        long minDur = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, preview);
        long pairedYuvStillDur = (still != null && !stillIsJpeg && !still.equals(preview))
                ? map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, still) : 0L;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        return CameraSelection.advertisedMaxFrameRate(
                constrainedMemory(context), lowers, uppers, minDur, pairedYuvStillDur);
    }

    private android.util.Range<Integer> resolveFpsRange(CameraCharacteristics info, Size preview,
                                                        Size still, boolean stillIsJpeg, FpsRequest req) {
        if (info == null || preview == null) return null;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        if (req != null && req.max == 60) {
            if (advertisedMaxFrameRate(activity, info, preview, still, stillIsJpeg) >= 60) {
                int idx = CameraSelection.selectFpsRangeIndex(lowers, uppers, 60, 60);
                if (idx >= 0) return ranges[idx];
            }
            int idx = CameraSelection.selectPreview30FpsRangeIndex(lowers, uppers);
            return idx >= 0 ? ranges[idx] : null;
        }
        if (req == null || req.max >= 30) {
            int idx = CameraSelection.selectPreview30FpsRangeIndex(lowers, uppers);
            return idx >= 0 ? ranges[idx] : null;
        }
        return null;
    }

    private void applyTargetFps(Client client) {
        if (closed || current != client || activeClient != client || paused
                || session == null || camera == null || reader == null)
            return;
        if (activeSource != null && activeFlashCaptureMode == 0 && needsSessionReconfigure(client)) {
            boolean wantHighFps = wantsHighFpsSession(client, activeSource);
            Size wantedPreview = desiredPreviewSize(client, activeSource);
            Log.i("iDroidCamera", "Camera2 reconfiguring preview -> " + wantedPreview
                    + (wantHighFps ? " (60 fps)" : " (30 fps)"));
            reconfigureSession(client);
            return;
        }
        Size preview = new Size(reader.getWidth(), reader.getHeight());
        Size still = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null;
        FpsRequest req = client.requestedFps;
        android.util.Range<Integer> resolved = resolveFpsRange(cameraInfo, preview, still, stillReaderIsJpeg, req);
        if (resolved == null ? targetFpsRange == null : resolved.equals(targetFpsRange)) return;
        targetFpsRange = resolved;
        Log.i("iDroidCamera", "Camera2 target FPS -> "
                + (resolved == null ? "default (<=30)" : resolved)
                + (req == null ? "" : " (requested " + req.min + "-" + req.max + ")"));
        // Remember the new range, but do not replace an active flash metering request.
        if (activeFlashCaptureMode != 0) return;
        try {
            repeatPreview(client, false);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w("iDroidCamera", "Failed to apply target FPS " + resolved + ", recovering", e);
            releaseCamera();
            lose();
        }
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return request(template, target, false);
    }

    private CaptureRequest request(int template, Surface target, boolean zoomOverride) throws CameraAccessException {
        return requestBuilder(template, target, CameraFlash.CMD_STILL_FLASH_OFF,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE, zoomOverride).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target, CameraFlash.CMD_STILL_FLASH_OFF,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE, false);
    }

    private CaptureRequest request(int template, Surface target, int flashMode, int aePrecaptureTrigger)
            throws CameraAccessException {
        return requestBuilder(template, target, flashMode, aePrecaptureTrigger, false).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target, int flashMode,
                                                  int aePrecaptureTrigger, boolean zoomOverride)
            throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        if (template == CameraDevice.TEMPLATE_PREVIEW && targetFpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange);
        }
        boolean highFps = template == CameraDevice.TEMPLATE_PREVIEW
                && targetFpsRange != null && targetFpsRange.getUpper() > 30;
        if (highFps && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        else if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        boolean supportsAeOn = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON);
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        int aeMode = CameraFlash.resolveAeMode(flashMode, torchOn, cameraHasFlash,
                supportsAeOn, supportsAeAutoFlash, supportsAeAlwaysFlash);
        if (aeMode >= 0) builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
        if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AWB_MODE_AUTO))
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        if (supportsMode(cameraInfo, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        // Disable HAL electronic video stabilization (EIS) to avoid multi-frame lookahead latency.
        if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF))
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        if (template == CameraDevice.TEMPLATE_PREVIEW) {
            if (supportsMode(cameraInfo, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CaptureRequest.EDGE_MODE_FAST))
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
            if (supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            if (supportsMode(cameraInfo, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST))
                builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                        CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && supportsRequestKey(cameraInfo, CaptureRequest.CONTROL_ENABLE_ZSL))
                builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, Boolean.FALSE);
            if (zoomOverride && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AVAILABLE_SETTINGS_OVERRIDES,
                            CaptureRequest.CONTROL_SETTINGS_OVERRIDE_ZOOM))
                builder.set(CaptureRequest.CONTROL_SETTINGS_OVERRIDE,
                        CaptureRequest.CONTROL_SETTINGS_OVERRIDE_ZOOM);
        } else if (template == CameraDevice.TEMPLATE_STILL_CAPTURE) {
            if (stillReaderIsJpeg) {
                builder.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
                builder.set(CaptureRequest.JPEG_ORIENTATION, 0);
            }
            if (supportsMode(cameraInfo, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_HIGH_QUALITY))
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            if (supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        }
        int hwFlash = CameraFlash.resolveFlashMode(flashMode, template == CameraDevice.TEMPLATE_STILL_CAPTURE,
                torchOn, cameraHasFlash, supportsAeAlwaysFlash);
        builder.set(CaptureRequest.FLASH_MODE, hwFlash);
        if (aePrecaptureTrigger != CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, aePrecaptureTrigger);
        applyMetering(activeClient, builder);
        builder.addTarget(target);
        return builder;
    }

    private void startPreview(Client client, Source source) {
        try {
            boolean highFpsMode = wantsHighFpsSession(client, source);
            Size still = source.still;
            Size preview = desiredPreviewSize(client, source);
            if (preview == null) preview = still;
            previewDowngraded = false;
            stillDowngradedToYuv = false;
            steppedDown = false;
            if (source != null && client.sentCameraId != null && !source.id.equals(client.sentCameraId)) {
                client.sentStillJpeg = null;
            }
            boolean sameRequest = source != null
                    && java.util.Objects.equals(configuredRequestSourceId, source.id)
                    && configuredRequestHighFps == highFpsMode
                    && java.util.Objects.equals(configuredRequestPreview, preview);
            if (!sameRequest) reconfigureAttempts = 0;
            configuredRequestSourceId = source != null ? source.id : null;
            configuredRequestHighFps = highFpsMode;
            configuredRequestPreview = preview;
            reader = makeReader(preview, 0);
            stillReaderIsJpeg = false;
            // Keep 60 fps sessions preview-only so a paired 4:3 4000x3000 JPEG stream cannot lock
            // the sensor into its 30 fps readout mode.
            if (!highFpsMode && !still.equals(preview)) {
                boolean wantJpeg = client.sentStillJpeg != null
                        ? client.sentStillJpeg
                        : supportsSize(jpegSizes(source.info), still);
                if (wantJpeg) {
                    stillReaderIsJpeg = true;
                    stillReader = makeJpegStillReader(still);
                } else {
                    stillReader = makeReader(still, 1);
                }
            }
            configureSessionOrRetry(client);
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    private boolean needsSessionReconfigure(Client client) {
        if (activeSource == null || reader == null) return false;
        boolean wantHighFps = wantsHighFpsSession(client, activeSource);
        Size wantedPreview = desiredPreviewSize(client, activeSource);
        if (wantedPreview == null) return false;
        boolean wantStill = !wantHighFps && !activeSource.still.equals(wantedPreview);
        Size currentPreview = new Size(reader.getWidth(), reader.getHeight());
        boolean previewMatches = wantedPreview.equals(currentPreview);
        boolean stillMatches = wantStill == (stillReader != null);
        boolean requestChanged = !java.util.Objects.equals(configuredRequestSourceId, activeSource.id)
                || configuredRequestHighFps != wantHighFps
                || !java.util.Objects.equals(configuredRequestPreview, wantedPreview);
        if (!CameraSelection.shouldReconfigureSession(steppedDown, requestChanged, previewMatches, stillMatches)) {
            return false;
        }
        return requestChanged || reconfigureAttempts < 3;
    }

    private void closePendingPreview() {
        Runnable close = closeReadyPreview;
        closeReadyPreview = null;
        if (close != null) close.run();
    }

    private void reconfigureSession(Client client) {
        reconfigureAttempts++;
        sessionGeneration++;
        if (session != null) { session.close(); session = null; }
        closePendingPreview();
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
        activeOutput = null;
        startPreview(client, activeSource);
    }

    private void configureSessionOrRetry(Client client) throws CameraAccessException, IOException {
        while (true) {
            try {
                configureSession(client);
                return;
            } catch (IllegalArgumentException e) {
                if (!stepDownConfiguration(client)) {
                    disconnect(client.socket);
                    return;
                }
            }
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        final int opened = generation;
        final int sess = sessionGeneration;
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || sess != sessionGeneration || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    // Consume any zoom update that arrived while the capture session was configuring.
                    if (!client.front) {
                        Float guestZoom = pendingGuestZoom != null ? pendingGuestZoom : client.userGuestZoom;
                        Float resolved = resolveZoom(cameraInfo, baseZoomRatio, guestZoom);
                        if (resolved != null) {
                            zoomRatio = resolved;
                            if (guestZoom != null) client.userGuestZoom = guestZoom;
                        }
                    }
                    // Revalidate 60 fps support against the live camera and configured preview size,
                    // and consume any frame-rate update that arrived during configuration.
                    Size previewSize = new Size(reader.getWidth(), reader.getHeight());
                    if (activeSource != null && activeFlashCaptureMode == 0 && needsSessionReconfigure(client)) {
                        reconfigureSession(client);
                        return;
                    }
                    Size pairedStill = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null;
                    client.supportsHighFps = activeSource != null
                            ? advertisedMaxFrameRate(activity, activeSource) >= 60
                            : advertisedMaxFrameRate(activity, cameraInfo, previewSize, pairedStill, stillReaderIsJpeg) >= 60;
                    targetFpsRange = resolveFpsRange(
                            cameraInfo, previewSize, pairedStill, stillReaderIsJpeg, client.requestedFps);
                    ImageReader still = stillReader != null ? stillReader : reader;
                    Size curStill = new Size(still.getWidth(), still.getHeight());
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    OutputStream out = client.socket.getOutputStream();
                    if (client.sentPreview == null) {
                        // The guest stream has one writer: the sender every frame and
                        // metadata packet already goes through. Written from here it could
                        // land inside a frame still queued from an earlier session.
                        final byte[] handshake = dimensions.array();
                        sender.post(() -> {
                            if (current != client || closed) return;
                            try {
                                out.write(handshake);
                            } catch (IOException e) {
                                disconnect(client.socket);
                            }
                        });
                        client.sentCameraId = camera.getId();
                        client.sentPreview = previewSize;
                        client.sentStill = curStill;
                        if (stillReader != null) {
                            client.sentStillJpeg = stillReaderIsJpeg;
                        }
                    } else {
                        if (!previewSize.equals(client.sentPreview) || !curStill.equals(client.sentStill)) {
                            if (!curStill.equals(client.sentStill)) {
                                client.streamSizesGen++;
                            }
                            byte[] update = new byte[17];
                            update[0] = (byte) CAMERA_FRAME_TAG_STREAM_SIZES;
                            System.arraycopy(dimensions.array(), 0, update, 1, 16);
                            sender.post(() -> {
                                if (current == client && !closed) {
                                    try { out.write(update); }
                                    catch (IOException e) { disconnect(client.socket); }
                                }
                            });
                            client.sentPreview = previewSize;
                            client.sentStill = curStill;
                        }
                        if (stillReader != null) {
                            client.sentStillJpeg = stillReaderIsJpeg;
                        }
                    }
                    activeOutput = out;
                    torchOn = TorchLink.cameraConfigured(camera.getId(), !client.front && cameraHasFlash, torch);
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight()
                          + (stillReaderIsJpeg ? " (JPEG)" : " (YUV)") + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio)
                          + (targetFpsRange == null ? "" : " fps " + targetFpsRange)
                          + (torchOn ? " torch=on" : ""));
                    repeatPreview(client, client.point.hasPoint());
                    TorchLink.cameraTorchSet(torch, torchOn);
                    if (!client.pendingStillShots.isEmpty()) {
                        drainDeferredStillShots(client);
                    }
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || sess != sessionGeneration || current != client || closed || paused) return;
                try {
                    if (!stepDownConfiguration(client)) {
                        disconnect(client.socket);
                        return;
                    }
                    configureSessionOrRetry(client);
                }
                catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            long[] useCases = cameraInfo != null
                    ? cameraInfo.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES) : null;
            List<OutputConfiguration> configs = new ArrayList<>();
            OutputConfiguration previewCfg = new OutputConfiguration(reader.getSurface());
            if (hasLongMode(useCases, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW))
                previewCfg.setStreamUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW);
            configs.add(previewCfg);
            if (stillReader != null) {
                OutputConfiguration stillCfg = new OutputConfiguration(stillReader.getSurface());
                if (hasLongMode(useCases, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE))
                    stillCfg.setStreamUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE);
                configs.add(stillCfg);
            }
            SessionConfiguration sessionConfig = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, configs, r -> handler.post(r), callback);
            android.util.Range<Integer> initialFps = resolveFpsRange(
                    cameraInfo,
                    new Size(reader.getWidth(), reader.getHeight()),
                    stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null,
                    stillReaderIsJpeg,
                    client.requestedFps);
            if (initialFps != null) {
                CaptureRequest.Builder sessionParams = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                sessionParams.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, initialFps);
                sessionConfig.setSessionParameters(sessionParams.build());
            }
            camera.createCaptureSession(sessionConfig);
        } else {
            List<Surface> targets = new ArrayList<>();
            targets.add(reader.getSurface());
            if (stillReader != null) targets.add(stillReader.getSurface());
            camera.createCaptureSession(targets, callback, handler);
        }
    }

    /**
     * Steps down to the next supported stream configuration before giving up high-resolution stills:
     *   1) display-bounded 1080p preview + high-res JPEG still
     *   2) display-bounded 1080p preview + high-res YUV still (original paired stream)
     *   3) preview-only
     * Step 2 is also permitted after the dimensions handshake because the still dimensions stay fixed.
     */
    private boolean stepDownConfiguration(Client client) throws IOException {
        if (activeSource != null && !previewDowngraded) {
            previewDowngraded = true;
            Size fallbackPreview = displayPreviewSize(activity, activeSource.sizes);
            if (fallbackPreview != null && (fallbackPreview.getWidth() != reader.getWidth()
                    || fallbackPreview.getHeight() != reader.getHeight())) {
                closePendingPreview();
                reader.close();
                reader = makeReader(fallbackPreview, 0);
                steppedDown = true;
                return true;
            }
        }
        if (stillReader != null && stillReaderIsJpeg && !stillDowngradedToYuv) {
            stillDowngradedToYuv = true;
            Size stillSize = new Size(stillReader.getWidth(), stillReader.getHeight());
            stillReader.close();
            stillReaderIsJpeg = false;
            stillReader = makeReader(stillSize, 1);
            steppedDown = true;
            return true;
        }
        if (stillReader == null)
            return false;
        stillReader.close();
        stillReader = null;
        stillReaderIsJpeg = false;
        steppedDown = true;
        return true;
    }

    private ImageReader makeJpegStillReader(Size size) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        boolean swap = rotation == 90 || rotation == 270;
        int wireW = swap ? height : width;
        int wireH = swap ? width : height;
        final int readerGeneration = generation;
        final int readerSessionGen = sessionGeneration;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.JPEG, 2);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean busy;

            @Override public void onImageAvailable(ImageReader source) {
                if (source != stillReader || readerGeneration != generation || readerSessionGen != sessionGeneration) return;
                Client targetClient = activeClient;
                OutputStream targetOut = activeOutput;
                if (targetClient == null || current != targetClient || targetOut == null) {
                    Image stale = source.acquireNextImage();
                    if (stale != null) stale.close();
                    return;
                }
                if (busy) return;
                Image next = source.acquireNextImage();
                if (next == null) return;
                byte[] jpeg;
                long ts;
                try (Image image = next) {
                    retries = errors = 0;
                    ts = image.getTimestamp();
                    ByteBuffer buf = image.getPlanes()[0].getBuffer();
                    jpeg = new byte[buf.remaining()];
                    buf.get(jpeg);
                }
                busy = true;
                final int stillGen = targetClient.streamSizesGen;
                targetClient.inFlightJpegStills++;
                jpegDecoder.post(() -> {
                    // Once JPEG bytes are acquired, finish delivering them across pause/resume as long
                    // as this guest Client stays connected; only drop if the stream was closed or replaced.
                    if (current != targetClient || closed) {
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(targetClient);
                        });
                        return;
                    }
                    // The decoded picture, or null: assigned once so the delivery below can capture it.
                    byte[] decoded = null;
                    try {
                        decoded = CameraJpeg.decodeToNv12Frame(jpeg, wireW, wireH, rotation, ts);
                    } catch (OutOfMemoryError | RuntimeException e) {
                        // transform() and bitmapToNv12Frame() allocate the whole picture. A throw here
                        // would end the jpeg decoder thread, and every later still would be lost silently.
                        Log.w("iDroidCamera", "Cannot decode Camera2 JPEG still (" + jpeg.length + " B)", e);
                    }
                    final byte[] frame = decoded;
                    if (current != targetClient || closed) {
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(targetClient);
                        });
                        return;
                    }
                    if (frame == null) {
                        // A still that will not decode is that still's failure, not the stream's: keep
                        // the session and the viewfinder, and let the next shutter try again.
                        Log.w("iDroidCamera", "Failed to decode Camera2 JPEG still (" + jpeg.length + " B)");
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(targetClient);
                            if (source == stillReader && readerGeneration == generation && readerSessionGen == sessionGeneration)
                                onImageAvailable(source);
                        });
                        return;
                    }
                    sender.post(() -> {
                        if (current == targetClient && !closed) {
                            if (targetClient.streamSizesGen != stillGen) {
                                Log.w("iDroidCamera", "Dropping stale Camera2 JPEG still after stream size change");
                            } else {
                                try {
                                    targetOut.write(frame);
                                    Log.i("iDroidCamera", "delivered Camera2 JPEG still " + wireW + "x" + wireH
                                            + " (" + (jpeg.length / 1024) + " KB)");
                                } catch (IOException e) {
                                    disconnect(targetClient.socket);
                                }
                            }
                        }
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(targetClient);
                            if (source == stillReader && readerGeneration == generation && readerSessionGen == sessionGeneration)
                                onImageAvailable(source);
                        });
                    });
                });
            }
        }, handler);
        return images;
    }

    private void finishInFlightJpeg(Client client) {
        if (client.inFlightJpegStills > 0) client.inFlightJpegStills--;
        if (client.inFlightJpegStills == 0 && client == activeClient && current == client
                && session != null && !stillReaderIsJpeg && !client.pendingStillShots.isEmpty()) {
            drainDeferredStillShots(client);
        }
    }

    private void drainDeferredStillShots(Client client) {
        if (client.pendingStillShots.isEmpty() || current != client || activeClient != client || session == null)
            return;
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) return;
        if (activeFlashCaptureMode != 0) return;
        if (afTimeoutScheduled) return;
        firePendingAfCaptures();
    }

    private ImageReader makeReader(Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        int bufCount = tag == 0 ? 2 : 1;
        byte[][] frames = new byte[bufCount][payload + width * height * 3 / 2];
        ByteBuffer[] headers = new ByteBuffer[bufCount];
        for (int i = 0; i < bufCount; i++) {
            frames[i][0] = (byte) tag;
            headers[i] = ByteBuffer.wrap(frames[i]).order(ByteOrder.LITTLE_ENDIAN);
        }
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        final int readerGeneration = generation;
        final int readerSessionGen = sessionGeneration;
        // acquireLatestImage needs free slots alongside the waiting preview and deferred readyImage.
        int maxImages = tag == 1 ? 2 : 4;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        ImageReader.OnImageAvailableListener listener = new ImageReader.OnImageAvailableListener() {
            private final Runnable drain = () -> onImageAvailable(images);
            private int inFlightSlot = -1;
            private int readySlot = -1;
            private Image readyImage;
            private Client readyClient;
            private OutputStream readyOut;
            private boolean readyIsShot;
            private int readyShotGen;
            private int statFrames;
            private int statOverwrites;
            private long statWindowStartNs;
            private long statWriteNs;

            void clearReady() {
                if (readyImage != null) {
                    readyImage.close();
                    readyImage = null;
                }
                readySlot = -1;
                readyClient = null;
                readyOut = null;
                readyIsShot = false;
            }

            @Override public void onImageAvailable(ImageReader source) {
                if (readerGeneration != generation || readerSessionGen != sessionGeneration
                        || (source != reader && source != stillReader)) return;
                Client targetClient = activeClient;
                OutputStream targetOut = activeOutput;
                if (targetClient == null || current != targetClient || targetOut == null) {
                    Image stale = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage();
                    if (stale != null) stale.close();
                    return;
                }
                if (tag == 1) {
                    if (inFlightSlot != -1) return;
                    Image next = source.acquireNextImage();
                    if (next == null) return;
                    pack(0, next, false);
                    dispatch(source, 0, targetClient, targetOut, false);
                    return;
                }
                // Drain in timestamp order while waiting for a flashed preview-only capture so a
                // later ordinary preview cannot skip over or replace the flashed frame.
                if (targetClient.previewShots.deferUntilFlashTimestamp(drain)) return;
                boolean ordered = targetClient.previewShots.awaitingFlash();
                for (;;) {
                    Image next = ordered ? source.acquireNextImage() : source.acquireLatestImage();
                    if (next == null) return;
                    boolean sending = inFlightSlot != -1;
                    int action = targetClient.previewShots.onFrameAcquired(next.getTimestamp(), sending);
                    if (ordered && !targetClient.previewShots.awaitingFlash()) {
                        handler.removeCallbacks(previewFlashTimeout);
                        targetClient.retryingPreviewFlash = false;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_DROP) {
                        next.close();
                        if (!ordered) return;
                        continue;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_STORE_PREVIEW
                            || action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL) {
                        int slot = 1 - inFlightSlot;
                        boolean isShot = action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL;
                        if (isShot) {
                            if (readyImage != null) {
                                readyImage.close();
                                readyImage = null;
                            }
                            pack(slot, next, true);
                        } else {
                            if (readySlot != -1 || readyImage != null) {
                                if (readyImage != null) readyImage.close();
                                statOverwrites++;
                            }
                            readyImage = next;
                        }
                        readySlot = slot;
                        readyClient = targetClient;
                        readyOut = targetOut;
                        readyIsShot = isShot;
                        readyShotGen = targetClient.previewShots.readerGeneration();
                        if (!ordered || isShot) return;
                        continue;
                    }
                    boolean isShot = action == CameraFlash.PreviewShotTracker.ACTION_SEND_STILL;
                    pack(0, next, isShot);
                    dispatch(source, 0, targetClient, targetOut, isShot);
                    if (isShot && !targetClient.pendingStillShots.isEmpty()
                            && !targetClient.previewShots.isBusyForNextFlash()) {
                        drainDeferredStillShots(targetClient);
                    }
                    return;
                }
            }

            private void pack(int slot, Image next, boolean isShot) {
                byte[] frame = frames[slot];
                ByteBuffer header = headers[slot];
                try (Image image = next) {
                    retries = errors = 0;
                    header.putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    ByteBuffer yBuf = y.getBuffer(), uBuf = u.getBuffer(), vBuf = v.getBuffer();
                    int yRow = y.getRowStride(), yPixel = y.getPixelStride();
                    int uRow = u.getRowStride(), uPixel = u.getPixelStride();
                    int vRow = v.getRowStride(), vPixel = v.getPixelStride();
                    if (DisplayLink.LOADED && (rotation == 0 || rotation == 180)
                            && yBuf.isDirect() && uBuf.isDirect() && vBuf.isDirect()) {
                        yuv.copy(frame, payload,
                                yBuf, yRow, yPixel,
                                uBuf, uRow, uPixel,
                                vBuf, vRow, vPixel,
                                true);
                    } else if (rotation == 0 && yPixel == 1
                            && CameraYuv.isInterleavedNv12(uBuf, uRow, uPixel, vBuf, vRow, vPixel,
                                    width, height, DisplayLink.LOADED)) {
                        yuv.copyNv12Direct(frame, payload, yBuf, yRow, uBuf, uRow, vBuf, vRow);
                    } else {
                        yuv.copy(frame, payload,
                                yBuf, yRow, yPixel,
                                uBuf, uRow, uPixel,
                                vBuf, vRow, vPixel,
                                false);
                    }
                    if (tag == 0) {
                        frame[0] = (byte) (isShot ? 1 : 0);
                    }
                }
            }

            private void dispatch(ImageReader source, int slot, Client targetClient,
                                  OutputStream targetOut, boolean isShot) {
                inFlightSlot = slot;
                byte[] frame = frames[slot];
                sender.post(() -> {
                    long writeNs = 0L;
                    if (current == targetClient && !closed) {
                        long t0 = tag == 0 ? System.nanoTime() : 0L;
                        try { targetOut.write(frame); }
                        catch (IOException e) { disconnect(targetClient.socket); }
                        if (tag == 0) writeNs = System.nanoTime() - t0;
                    }
                    final long frameWriteNs = writeNs;
                    handler.post(() -> {
                        inFlightSlot = -1;
                        if (readerGeneration != generation || readerSessionGen != sessionGeneration) {
                            clearReady();
                            return;
                        }
                        if (tag == 0) {
                            long nowNs = System.nanoTime();
                            if (statWindowStartNs == 0L) {
                                statWindowStartNs = nowNs;
                            } else {
                                statFrames++;
                                statWriteNs += frameWriteNs;
                                if (statFrames >= 60) {
                                    double elapsedS = Math.max(0.001, (nowNs - statWindowStartNs) / 1e9);
                                    double fps = statFrames / elapsedS;
                                    double avgWriteMs = (statWriteNs / (double) statFrames) / 1e6;
                                    Log.i("iDroidCamera", String.format(java.util.Locale.US,
                                            "preview %dx%d: %.1f fps, overwrites=%d, write=%.1f ms",
                                            width, height, fps, statOverwrites, avgWriteMs));
                                    statFrames = 0;
                                    statOverwrites = 0;
                                    statWriteNs = 0L;
                                    statWindowStartNs = nowNs;
                                }
                            }
                        }
                        if (tag == 1) {
                            onImageAvailable(source);
                            return;
                        }
                        if (readySlot != -1) {
                            int nextSlot = readySlot;
                            Image pendingImg = readyImage;
                            Client rc = readyClient;
                            OutputStream ro = readyOut;
                            boolean shot = readyIsShot;
                            int shotGen = readyShotGen;
                            readyImage = null;
                            readySlot = -1;
                            readyClient = null;
                            readyOut = null;
                            readyIsShot = false;
                            if (rc == activeClient && current == rc && source == reader && ro != null) {
                                rc.previewShots.clearPending(shotGen);
                                if (!shot) {
                                    Image latest = !rc.previewShots.awaitingFlash()
                                            ? source.acquireLatestImage() : null;
                                    if (latest != null) {
                                        if (pendingImg != null) {
                                            pendingImg.close();
                                            statOverwrites++;
                                        }
                                        pack(nextSlot, latest, false);
                                    } else if (pendingImg != null) {
                                        pack(nextSlot, pendingImg, false);
                                    } else {
                                        return;
                                    }
                                } else if (pendingImg != null) {
                                    pendingImg.close();
                                }
                                dispatch(source, nextSlot, rc, ro, shot);
                                if (shot && !rc.pendingStillShots.isEmpty()
                                        && !rc.previewShots.isBusyForNextFlash()) {
                                    drainDeferredStillShots(rc);
                                }
                            } else if (pendingImg != null) {
                                pendingImg.close();
                            }
                            return;
                        }
                        Client cur = activeClient;
                        if (cur != null && current == cur && source == reader
                                && cur.previewShots.awaitingFlash()) {
                            onImageAvailable(source);
                        }
                    });
                });
            }
        };
        if (tag == 0) {
            closeReadyPreview = () -> {
                try {
                    java.lang.reflect.Method clear = listener.getClass().getDeclaredMethod("clearReady");
                    clear.setAccessible(true);
                    clear.invoke(listener);
                } catch (ReflectiveOperationException ignored) {}
            };
        }
        images.setOnImageAvailableListener(listener, handler);
        return images;
    }

    private void captureStill(Client client, int flashMode) {
        if (current != client || closed) return;
        if (activeClient != client || session == null) {
            // If a shutter arrives while paused/reopening, keep it queued on the surviving Client.
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) {
            // Keep non-JPEG stills behind any in-flight JPEG from an earlier session so still
            // delivery remains strictly FIFO across a JPEG-to-YUV/preview fallback on resume.
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (activeFlashCaptureMode != 0) {
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        boolean flashNeeded = flashMode != CameraFlash.CMD_STILL_FLASH_OFF && !torchOn && cameraHasFlash;
        if (stillReader == null && client.previewShots.isBusyForNextFlash()) {
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (stillReader == null && !flashNeeded && client.pendingStillShots.isEmpty() && !afTimeoutScheduled) {
            client.previewShots.requestPlainShot();
            return;
        }
        boolean afScanning = cameraHasAutoFocus && (lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                || lastAfState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN);
        if (afTimeoutScheduled || afScanning) {
            client.pendingStillShots.addLast(flashMode);
            if (!afTimeoutScheduled) {
                afTimeoutScheduled = true;
                handler.postDelayed(afCaptureTimeout, 350);
            }
            return;
        }
        if (!client.pendingStillShots.isEmpty()) {
            client.pendingStillShots.addLast(flashMode);
            firePendingAfCaptures();
            return;
        }
        startStillCapture(client, flashMode);
    }

    private void firePendingAfCaptures() {
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        Client client = activeClient;
        if (client == null || current != client || session == null || client.pendingStillShots.isEmpty()) return;
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) return;
        // A synchronous capture failure can close the session and requeue the same shutter.
        while (session != null && activeClient == client && current == client
                && !client.pendingStillShots.isEmpty() && activeFlashCaptureMode == 0) {
            if (stillReader == null && client.previewShots.isBusyForNextFlash()) break;
            int flashMode = client.pendingStillShots.removeFirst();
            startStillCapture(client, flashMode);
        }
    }

    private void startStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        // Only take the bright-scene Auto shortcut when live exposure metadata confirms bright light.
        boolean isDarkOrUnknown = lastSceneMeta == null || !lastSceneMeta.isConfirmedBright();
        if (CameraFlash.needsAePrecapture(flashMode, torchOn, cameraHasFlash,
                supportsAeAutoFlash, supportsAeAlwaysFlash, lastAeState, isDarkOrUnknown)) {
            beginAePrecapture(client, flashMode);
            return;
        }
        boolean previewStillRequest = !torchOn && cameraHasFlash
                && (flashMode == CameraFlash.CMD_STILL_FLASH_ON
                    || (flashMode == CameraFlash.CMD_STILL_FLASH_AUTO && supportsAeAutoFlash && isDarkOrUnknown));
        if (stillReader == null && !previewStillRequest) {
            client.retryingPreviewFlash = false;
            client.previewShots.requestPlainShot();
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void beginAePrecapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null || reader == null) return;
        activeFlashCaptureMode = flashMode;
        waitingForAePrecapture = true;
        precaptureTriggerFrame = -1;
        final CameraCaptureSession activeSession = session;
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), flashMode,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE),
                    previewCallback, handler);
            CaptureRequest precapture = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(),
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(precapture, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    if (s != session || s != activeSession || !waitingForAePrecapture) return;
                    precaptureTriggerFrame = result.getFrameNumber();
                    Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                    if (ae != null) {
                        lastAeState = ae;
                        if (CameraFlash.isAePrecaptureDone(ae)) finishAePrecapture();
                    }
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (s == session && s == activeSession && waitingForAePrecapture)
                        finishAePrecapture();
                }
            }, handler);
            handler.removeCallbacks(aePrecaptureTimeout);
            handler.postDelayed(aePrecaptureTimeout, AE_PRECAPTURE_TIMEOUT_MS);
        } catch (CameraAccessException | IllegalStateException e) {
            if (stillReader == null) {
                recoverPreviewFlash();
                return;
            }
            activeFlashCaptureMode = 0;
            waitingForAePrecapture = false;
            precaptureTriggerFrame = -1;
            lose();
        }
    }

    private void finishAePrecapture() {
        handler.removeCallbacks(aePrecaptureTimeout);
        if (!waitingForAePrecapture) return;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        Client client = activeClient;
        int flashMode = activeFlashCaptureMode;
        if (client == null || current != client || session == null) {
            activeFlashCaptureMode = 0;
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void fireStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        Surface target = stillReader != null ? stillReader.getSurface() : reader != null ? reader.getSurface() : null;
        if (target == null) return;
        final boolean finishFlash = activeFlashCaptureMode != 0;
        final boolean previewFlashShot = stillReader == null;
        final CameraCaptureSession activeSession = session;
        if (previewFlashShot) client.previewShots.expectFlashShot(flashMode);
        try {
            if (flashMode != CameraFlash.CMD_STILL_FLASH_OFF)
                Log.i("iDroidCamera", "capturing still with flash=" + flashMode + " ae=" + lastAeState);
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, target,
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req,
                                                       long timestamp, long frameNumber) {
                    if (previewFlashShot && s == session && s == activeSession && current == client)
                        client.previewShots.setFlashTimestamp(timestamp);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    if (finishFlash && s == session && s == activeSession)
                        finishFlashCapture(client);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (s != session || s != activeSession || current != client) return;
                    if (previewFlashShot) {
                        handler.removeCallbacks(previewFlashTimeout);
                        client.previewShots.cancelFlashShot();
                    }
                    if (finishFlash) finishFlashCapture(client);
                    if (!paused && !lost) disconnect(client.socket);
                }
            }, handler);
            if (previewFlashShot) handler.postDelayed(previewFlashTimeout, PREVIEW_FLASH_TIMEOUT_MS);
        } catch (CameraAccessException | IllegalStateException e) {
            activeFlashCaptureMode = 0;
            if (previewFlashShot) {
                recoverPreviewFlash();
                return;
            }
            lose();
        }
    }

    private void recoverPreviewFlash() {
        Client client = activeClient;
        if (client == null || client != current
                || (!waitingForAePrecapture && !client.previewShots.awaitingFlash())) return;
        // Closing the reader restores the unmatched shutter at the front of the queue.
        // Try it once on a fresh session, even if ordinary previews reset the camera retry count.
        if (client.retryingPreviewFlash) {
            Log.w("iDroidCamera", "No matching preview still after camera restart");
            disconnect(client.socket);
            return;
        }
        client.retryingPreviewFlash = true;
        releaseCamera();
        lose();
    }

    private void finishFlashCapture(Client client) {
        activeFlashCaptureMode = 0;
        if (session == null || reader == null || current != client || activeClient != client) return;
        if (needsSessionReconfigure(client)) {
            deferredFocusRelease = false;
            applyTargetFps(client);
            return;
        }
        if (deferredFocusRelease) {
            deferredFocusRelease = false;
            releaseFocus.run();
            if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
            return;
        }
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()),
                    previewCallback, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            lose();
            return;
        }
        if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
    }

    private void maybeSendSceneMeta(TotalCaptureResult result) {
        Client client = activeClient;
        if (client == null || current != client || closed || !client.sceneMetaEnabled
                || client.sentPreview == null || activeFlashCaptureMode != 0 || torchOn) return;
        boolean aeSettled = lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED;
        if (!aeSettled) {
            // Avoid overwriting persisted dark-scene metadata with un-converged AE frames
            // right after a Video preview -> record stream reopen. Allow fallback after 10
            // frames for HALs that always report AE_STATE_INACTIVE.
            if (++unstableAeFrames < 10) return;
        } else {
            unstableAeFrames = 0;
        }
        Long expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Float aperture = result.get(CaptureResult.LENS_APERTURE);
        boolean prevDark = lastSceneMeta != null ? lastSceneMeta.isDark() : lastKnownDarkScene;
        CameraFlash.SceneMeta meta = CameraFlash.computeSceneMeta(
                expNs != null ? expNs : 0L,
                iso != null ? iso : 0,
                aperture != null ? aperture : cameraAperture,
                lastAeState,
                prevDark);
        lastSceneMeta = meta;
        lastKnownDarkScene = meta.isDark();
        framesSinceSceneMeta++;
        if (!CameraFlash.shouldSendSceneMeta(lastSentSceneMeta, meta, framesSinceSceneMeta)) return;
        lastSentSceneMeta = meta;
        framesSinceSceneMeta = 0;
        byte[] packet = CameraFlash.encodeSceneMeta(meta);
        sender.post(() -> {
            if (current != client || closed) return;
            try {
                client.socket.getOutputStream().write(packet);
            } catch (IOException e) {
                disconnect(client.socket);
            }
        });
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (activeClient == null || session == null) {
                // Only the log: the request reaches here before there is a session to apply it to,
                // so nothing happens and the guest is told nothing. Not a drop: a request that a
                // takeover is holding is applied when the session is ready.
                Log.w("iDroidCamera", "torch: no camera session yet, on=" + on);
                return;
            }
            // The socket reader can accept a newer ON/OFF while this setter waits behind
            // onConfigured. Do not replay a request that the newer command already revoked.
            if (!TorchLink.isCurrentCameraRequest(torch, on)) return;
            if (torchOn != on) {
                torchOn = on;
                if (activeFlashCaptureMode == 0) {
                    try {
                        session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), previewCallback, handler);
                    } catch (CameraAccessException | IllegalStateException e) {
                        releaseCamera();  // or the reopening would undo a later request
                        lose();
                        return;
                    }
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void detachForHandoff(Client owner) {
        if (activeClient != owner) return;
        handler.removeCallbacks(releaseFocus);
        deferredFocusRelease = false;
        owner.scanning = false;
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        handler.removeCallbacks(applyZoomTask);
        handler.removeCallbacks(aePrecaptureTimeout);
        handler.removeCallbacks(previewFlashTimeout);
        if (activeFlashCaptureMode != 0) {
            releaseCamera();
            return;
        }
        owner.previewShots.onReaderClosed(false);
        activeClient = null;
        activeOutput = null;
        lastSentSceneMeta = null;
        framesSinceSceneMeta = 0;
        handler.removeCallbacks(deferredRelease);
        handler.postDelayed(deferredRelease, HOT_HANDOFF_MS);
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        sessionGeneration++;
        handler.removeCallbacks(deferredRelease);
        handler.removeCallbacks(releaseFocus);
        deferredFocusRelease = false;
        if (activeClient != null) activeClient.scanning = false;
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
        handler.removeCallbacks(applyZoomTask);
        lastPhysicalId = null;
        handler.removeCallbacks(aePrecaptureTimeout);
        handler.removeCallbacks(previewFlashTimeout);
        if (waitingForAePrecapture && activeFlashCaptureMode != 0
                && activeClient != null && activeClient == current && !closed) {
            // Return an unsubmitted flash shutter to the surviving client in FIFO order.
            activeClient.pendingStillShots.addFirst(activeFlashCaptureMode);
        }
        activeFlashCaptureMode = 0;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
        lastSceneMeta = null;
        lastSentSceneMeta = null;
        framesSinceSceneMeta = 0;
        unstableAeFrames = 0;
        if (activeClient != null) {
            int restoredFlash = activeClient.previewShots.onReaderClosed(activeClient == current && !closed);
            if (restoredFlash != 0) activeClient.pendingStillShots.addFirst(restoredFlash);
        }
        activeClient = null;
        activeOutput = null;
        activeSource = null;
        baseZoomRatio = null;
        targetFpsRange = null;
        torchOn = false;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        TorchLink.cameraClosed(torch);
        cameraInfo = null;
        cameraHasAutoFocus = false;
        cameraHasFlash = false;
        stillReaderIsJpeg = false;
        previewDowngraded = false;
        stillDowngradedToYuv = false;
        steppedDown = false;
        configuredRequestSourceId = null;
        configuredRequestHighFps = false;
        configuredRequestPreview = null;
        reconfigureAttempts = 0;
        closePendingPreview();
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    private static void shutdown(LocalSocket socket) {
        if (socket == null) return;
        FileDescriptor fd = socket.getFileDescriptor();
        if (fd != null) {
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) {}
        }
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    /**
     * MainActivity was made again (dark mode, a font size, a language, iOS restarted) and this
     * link, paused by onStop, goes on in the new one: iOS does not reconnect a stream that is cut.
     * False if it serves another system or its listener has ended: the caller makes a new one.
     */
    synchronized boolean adopt(Activity next) {
        if (bound == null || !path.equals(new File(Kernel.home(next), "camera.sock"))) return false;
        activity = next;
        return true;
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            if (closed) return;
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
            for (LocalSocket zoomPeer : zoomPeers) disconnect(zoomPeer);
            shutdown(bound);  // wake accept(); the listener thread owns the descriptors
            bound = null;
            notifyAll();
        }
        if (peer != null) disconnect(peer.socket);
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
        jpegThread.quitSafely();
    }
}
