# SPDX-License-Identifier: GPL-3.0-or-later
"""Make MainActivity's window again, as for dark mode, while iOS streams from the real CameraLink."""

from pathlib import Path
import subprocess
import tempfile
import unittest

from test_camera_link import PANEL, PURE_SOURCES, STUBS, write_stub


def block(source, signature):
    """The method, or nothing where the source has none: Android's own then answers (Window below)."""
    start = source.find(signature)
    if start < 0:
        return ""
    end = source.index("{", start) + 1
    depth = 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


WINDOW = """package dev.idroid.panel;
/** What MainActivity does with its camera link, in Activity's order (performDestroyActivity, performLaunchActivity). */
class Window extends android.app.Activity {
    Object last;
    Object getLastNonConfigurationInstance() { return last; }
    @Override public int checkSelfPermission(String p) { return 0; }
    CameraLink camera;
    void create(Object kept) { last = kept; ADOPT }
    void start() { openCameraLink(); }
    void stop() { if (camera != null) camera.pause(); }
    void destroy() { if (camera != null) { camera.close(); camera = null; } }
    METHODS
}
"""

ACTIVITY = """
        extends android.content.Context
        public void runOnUiThread(Runnable r) { r.run(); }
        public void requestPermissions(String[] p, int code) {}
        public android.view.WindowManager getWindowManager() { return null; }
        public Object onRetainNonConfigurationInstance() { return null; }
"""

CAMERA = {  # one back camera, whose opening is counted
    "android.hardware.camera2.CameraCharacteristics": STUBS["android.hardware.camera2.CameraCharacteristics"].replace(
        "public <T> T get(Key<T> key) { return null; }", """@SuppressWarnings("unchecked") public <T> T get(Key<T> key) {
            if (key == LENS_FACING) return (T) (Object) LENS_FACING_BACK;
            return key == SCALER_STREAM_CONFIGURATION_MAP
                    ? (T) new android.hardware.camera2.params.StreamConfigurationMap() : null;
        }"""),
    "android.hardware.camera2.params.StreamConfigurationMap": """
        public android.util.Size[] getOutputSizes(int format) {
            return new android.util.Size[] {new android.util.Size(1920, 1080)};
        }
        public long getOutputMinFrameDuration(int format, android.util.Size size) { return 0L; }
    """,
    "android.hardware.camera2.CameraManager": STUBS["android.hardware.camera2.CameraManager"]
        .replace("return new String[0];", 'return new String[] {"0"};')
        .replace("""android.os.Handler h)
                throws CameraAccessException {}""", """android.os.Handler h)
                throws CameraAccessException { ++opened; }
        public static volatile int opened;"""),
}

DRIVER = """package dev.idroid.panel;
import android.net.*;
import java.io.*;
import java.util.concurrent.*;
public class Driver {
    /** iOS's end of a camera stream: the back camera, open until somebody shuts it down. */
    static class Stream extends LocalSocket {
        final PipedOutputStream guest = new PipedOutputStream(); final PipedInputStream in; volatile boolean cut;
        Stream() throws IOException { in = new PipedInputStream(guest); guest.write(5); guest.flush(); }
        @Override public InputStream getInputStream() { return in; }
        @Override public void shutdownInput() { cut = true; }
    }
    static void check(boolean ok, String what) { if (!ok) { System.out.println("FAIL " + what); System.exit(1); } }
    static Object field(CameraLink l, String name) throws Exception { java.lang.reflect.Field f = CameraLink.class.getDeclaredField(name); f.setAccessible(true); return f.get(l); }
    /** Android's order: the old window stops, is asked what to keep and is destroyed, then the new one starts. */
    static Window again(Window old, boolean ends) {
        old.stop(); Object kept = old.onRetainNonConfigurationInstance(); old.destroy();
        Window next = new Window(); next.create(kept);
        if (ends) next.destroy(); else next.start();
        return next;
    }
    static Stream stream; static Window window;
    static void open() throws Exception {
        window = new Window(); stream = new Stream(); LocalServerSocket.queuedPeer = stream;
        window.create(null); window.start();
        for (int i = 0; i < 200 && android.hardware.camera2.CameraManager.opened == 0; i++) Thread.sleep(10);
        check(android.hardware.camera2.CameraManager.opened == 1 && !stream.cut, "iOS's stream did not start");
    }
    public static void main(String[] a) throws Exception {
        Kernel.homeDir = new File(a[1]);
        open(); LocalServerSocket listener = LocalServerSocket.lastCreated;
        switch (a[0]) {
            case "kept":
                Window next = again(window, false); next = again(next, false);
                check(!stream.cut, "a window made again cut iOS's camera stream");
                check(field(next.camera, "current") != null && listener == LocalServerSocket.lastCreated && listener.closeCount == 0, "the link was made anew");
                check(android.hardware.camera2.CameraManager.opened == 3, "the camera stays away in the new window");
                check(field(next.camera, "activity") == next, "the link holds an activity that is gone");
                next.stop(); next.destroy();
                check(stream.cut && listener.closedLatch.await(2, TimeUnit.SECONDS), "leaving for good did not end the link");
                break;
            case "ends":  // the new window finishes in onCreate
                again(window, true);
                check(stream.cut && listener.closedLatch.await(2, TimeUnit.SECONDS), "a link nobody has was left open");
                break;
            case "dead":  // the listener ended after errors: only a new link serves iOS's next stream
                LocalServerSocket.spontaneousAcceptError = new IOException("no descriptors"); listener.wake();
                check(listener.closedLatch.await(5, TimeUnit.SECONDS), "the listener did not end");
                LocalServerSocket.spontaneousAcceptError = null;
                again(window, false);
                check(LocalServerSocket.lastCreated != listener, "a link without a listener was kept");
                break;
            case "other":  // another system's window
                Kernel.homeDir = new File(a[1], "other"); Kernel.homeDir.mkdirs();
                again(window, false);
                check(stream.cut && listener.closedLatch.await(2, TimeUnit.SECONDS), "the last system's link was left open");
                check(LocalServerSocket.lastCreated != listener, "the new system has no link");
        }
        System.out.println("done"); System.exit(0);
    }
}
"""


class CameraWindowChangeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        src, cls.out = Path(cls.tmp.name, "src"), Path(cls.tmp.name, "out")
        cls.out.mkdir()
        for name, body in {**STUBS, **CAMERA, "android.app.Activity": ACTIVITY}.items():
            write_stub(src, name, body)
        main = (PANEL / "MainActivity.java").read_text(encoding="utf-8")
        adopt = block(main, "private void adoptCameraLink()")
        methods = [block(main, "public Object onRetainNonConfigurationInstance()"), adopt,
                   block(main, "private void openCameraLink()")]
        # What onCreate does before it may finish(): a link taken later would be lost there.
        begins = block(main, "protected void onCreate(").split("finish();")[0]
        window = WINDOW.replace("ADOPT", "adoptCameraLink();" if "adoptCameraLink();" in begins else "").replace("METHODS", "\n".join(methods))
        (src / "dev/idroid/panel/Window.java").write_text(window, encoding="utf-8")
        (src / "dev/idroid/panel/Driver.java").write_text(DRIVER, encoding="utf-8")
        built = subprocess.run(
            ["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8", "-d", str(cls.out),
             *map(str, src.rglob("*.java")), *(str(PANEL / name) for name in PURE_SOURCES)],
            capture_output=True, text=True)
        if built.returncode:
            raise AssertionError(built.stdout + built.stderr)

    def drive(self, what):
        home = Path(self.tmp.name, what)
        home.mkdir()
        run = subprocess.run(["java", "-cp", str(self.out), "dev.idroid.panel.Driver", what, str(home)],
                             capture_output=True, text=True, timeout=30)
        self.assertEqual("done\n", run.stdout, run.stderr)

    def test_stream_goes_on(self):
        self.drive("kept")

    def test_window_that_ends_at_once(self):
        self.drive("ends")

    def test_link_without_a_listener(self):
        self.drive("dead")

    def test_another_systems_window(self):
        self.drive("other")


if __name__ == "__main__":
    unittest.main()
