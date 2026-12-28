# SPDX-License-Identifier: GPL-3.0-or-later
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest
ROOT = Path(__file__).resolve().parents[2]
def block(source, signature):
    start=source.index(signature); end=source.index("{",start)+1; depth=1
    while depth:
        depth+=(source[end]=="{")-(source[end]=="}"); end+=1
    return source[start:end]

JAVA = 'public class CpuRefresh {\n static class Context {}\n static class RefreshMode {\n  static int selected; int hz;\n  static RefreshMode current(Context c) { RefreshMode m=new RefreshMode();m.hz=selected;return m; }\n }\n static float screen;\n static float allowedRate(Context c, boolean saver) { return screen; }\n __METHOD__\n public static void main(String[] args) {\n  for(int chosen:new int[]{0,60,120}) for(float hardware:new float[]{0,5,30,59.94f,60,90,120,144}) {\n   RefreshMode.selected=chosen;screen=hardware;\n   int expected=chosen<=0 || hardware<10 ? 0 : Math.round(Math.min(Math.min(chosen,60),hardware));\n   int actual=limitedRate(new Context());\n   if(actual!=expected) throw new AssertionError("selected "+chosen+" at panel "+hardware+": "+actual+" != "+expected);\n  }\n  System.out.println("CPU refresh: selected equality, lower panel, Auto and missing rate: OK");\n }\n}\n'

NATIVE_COALESCE = r'''
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "kernel/display_link.h"

static void check(int ok, const char* why) {
  if (!ok) { fprintf(stderr, "%s\n", why); exit(1); }
}

static int superseded_calls;
static int superseded_ret;
static int superseded(int fd) {
  (void)fd;
  ++superseded_calls;
  return superseded_ret;
}

__PEEK_HELPERS__

struct Decision {
  int64_t not_before_ns;
  int skip_late;
  int skip_superseded;
  int skip;
};

static struct Decision decide(int fd, int64_t guest_period_ns, int64_t live_period_ns,
                              int64_t not_before_ns, int64_t t0,
                              uint32_t* timed_seq_io, int64_t* timed_ns_io) {
  uint32_t timed_seq = *timed_seq_io;
  int64_t timed_ns = *timed_ns_io;
__DECISION_SLICE__
  *timed_seq_io = timed_seq;
  *timed_ns_io = timed_ns;
  return (struct Decision){not_before_ns, skip_late, skip_superseded, skip};
}

static void send_pkt(int fd, struct DisplayPacket p) {
  check(send(fd, &p, sizeof p, 0) == (ssize_t)sizeof p, "send DisplayPacket");
}

int main(void) {
  int fds[2];
  check(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, fds) == 0, "socketpair");
  const int64_t k120 = display_refresh_period_ns(120.0f);
  const int64_t k60 = display_refresh_period_ns(60.0f);

  // 1. Throttled (120 -> 60 Hz) outside fling (superseded() == 0): must clear not_before_ns,
  // step over queued IDTM, coalesce past it as skip_superseded, and preserve IDTM for next loop.
  {
    const uint64_t next_ts = 5000000000ULL;
    send_pkt(fds[0], (struct DisplayPacket){kDisplayFrameTime, 42, (uint32_t)next_ts, (uint32_t)(next_ts >> 32), 0});
    send_pkt(fds[0], (struct DisplayPacket){kDisplayFrame, 1, 0, 42, 0});
    uint32_t timed_seq = 0;
    int64_t timed_ns = 0;
    superseded_calls = 0;
    superseded_ret = 0;
    struct Decision d = decide(fds[1], k120, k60, 4990000000LL, 4980000000LL, &timed_seq, &timed_ns);
    check(d.not_before_ns == 0, "throttled frame kept not_before_ns");
    check(!d.skip_late && d.skip_superseded && d.skip, "throttled frame failed to coalesce past IDTM");
    check(superseded_calls == 0, "throttled frame fell through to superseded()");
    check(timed_seq == 42 && timed_ns == (int64_t)next_ts, "IDTM not preserved for next iteration");
    struct DisplayPacket next = {0};
    check(recv(fds[1], &next, sizeof next, MSG_DONTWAIT) == (ssize_t)sizeof next &&
          next.magic == kDisplayFrame && next.c == 42, "queued IDFR was consumed or lost");
  }

  // 2. Throttled with IDTM alone (no IDFR yet): must NOT drop the current frame, still saves IDTM.
  {
    const uint64_t next_ts = 6000000000ULL;
    send_pkt(fds[0], (struct DisplayPacket){kDisplayFrameTime, 43, (uint32_t)next_ts, (uint32_t)(next_ts >> 32), 0});
    uint32_t timed_seq = 0;
    int64_t timed_ns = 0;
    struct Decision d = decide(fds[1], k120, k60, 5990000000LL, 5980000000LL, &timed_seq, &timed_ns);
    check(d.not_before_ns == 0 && !d.skip, "throttled frame dropped on IDTM alone");
    check(timed_seq == 43 && timed_ns == (int64_t)next_ts, "lonely IDTM not preserved");
  }

  // 3. Throttled with empty socket: never drops the last frame.
  {
    uint32_t timed_seq = 0;
    int64_t timed_ns = 0;
    struct Decision d = decide(fds[1], k120, k60, 7000000000LL, 6990000000LL, &timed_seq, &timed_ns);
    check(d.not_before_ns == 0 && !d.skip, "throttled frame dropped on empty socket");
  }

  // 4. Throttled with IDFC (colour update) queued: must NOT skip or consume colour packet.
  {
    struct DisplayColorPacket cp = {kDisplayFrameColor, {1, 0, 0, 0, 1, 0, 0, 0, 1}};
    check(send(fds[0], &cp, sizeof cp, 0) == (ssize_t)sizeof cp, "send IDFC");
    uint32_t timed_seq = 0;
    int64_t timed_ns = 0;
    struct Decision d = decide(fds[1], k120, k60, 8000000000LL, 7990000000LL, &timed_seq, &timed_ns);
    check(!d.skip, "throttled frame skipped on IDFC");
    struct DisplayColorPacket got = {0};
    check(recv(fds[1], &got, sizeof got, MSG_DONTWAIT) == (ssize_t)sizeof got &&
          got.magic == kDisplayFrameColor, "IDFC was consumed by peek");
  }

  // 5. Unthrottled (120 -> 120 Hz): future timed frame stays paced; late timed frame skips as late.
  {
    const uint64_t next_ts = 9000000000ULL;
    send_pkt(fds[0], (struct DisplayPacket){kDisplayFrameTime, 44, (uint32_t)next_ts, (uint32_t)(next_ts >> 32), 0});
    send_pkt(fds[0], (struct DisplayPacket){kDisplayFrame, 1, 0, 44, 0});
    uint32_t timed_seq = 0;
    int64_t timed_ns = 0;
    struct Decision d = decide(fds[1], k120, k120, 8990000000LL, 8980000000LL, &timed_seq, &timed_ns);
    check(d.not_before_ns == 8990000000LL && !d.skip, "unthrottled future frame skipped");
    check(timed_seq == 44 && timed_ns == (int64_t)next_ts, "unthrottled peek lost IDTM");
    struct Decision d2 = decide(fds[1], k120, k120, 8990000000LL, 8995000000LL, &timed_seq, &timed_ns);
    check(d2.skip_late && !d2.skip_superseded && d2.skip, "unthrottled late frame not counted as late");
    struct DisplayPacket next = {0};
    check(recv(fds[1], &next, sizeof next, MSG_DONTWAIT) == (ssize_t)sizeof next &&
          next.magic == kDisplayFrame && next.c == 44, "unthrottled IDFR lost");
  }

  close(fds[0]);
  close(fds[1]);
  puts("throttled coalescing past IDTM: OK");
  return 0;
}
'''

class CpuRefreshLimitTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_real_selected_rate_helper(self):
        source=(ROOT/"app/src/dev/idroid/panel/Gpu.java").read_text()
        method=block(source,"static int limitedRate(")
        with tempfile.TemporaryDirectory() as d:
            p=Path(d); (p/"CpuRefresh.java").write_text(JAVA.replace("__METHOD__",method))
            subprocess.run(["javac","--release","8","-d",d,str(p/"CpuRefresh.java")],check=True,timeout=30)
            subprocess.run(["java","-cp",d,"CpuRefresh"],check=True,timeout=30)

    @unittest.skipUnless(shutil.which(os.environ.get("CC", "cc")), "requires a C compiler")
    def test_throttled_coalescing_past_idtm(self):
        source = (ROOT / "app/jni/display.c").read_text()
        helpers = "\n".join(block(source, sig) for sig in (
            "static int next_is_frame(", "static int peek_next_frame("))
        serve = block(source, "static void serve(")
        start = serve.index("      const int throttled = display_rate_is_throttled(")
        end = serve.index("      t0 = mono_ns();", start)
        native = (NATIVE_COALESCE
                  .replace("__PEEK_HELPERS__", helpers)
                  .replace("__DECISION_SLICE__", serve[start:end]))
        with tempfile.TemporaryDirectory() as d:
            p = Path(d)
            (p / "coalesce.c").write_text(native)
            subprocess.run(
                [os.environ.get("CC", "cc"), "-std=c11", "-O1", "-Wall", "-Wextra", "-Werror",
                 f"-I{ROOT}", str(p / "coalesce.c"), "-o", str(p / "coalesce")],
                check=True, timeout=30)
            subprocess.run([str(p / "coalesce")], check=True, timeout=10)
if __name__=="__main__": unittest.main()
