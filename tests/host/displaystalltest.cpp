// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../gpu/host/display_stall.hpp"

#include <cassert>
#include <cstdio>

using idroid::display_stall::stalled;

int main() {
  constexpr int64_t kMs = 1000000;
  constexpr int64_t kWindow = 5000 * kMs;
  const int64_t full_at = 100000 * kMs;

  // The window runs from when the pool became full, never from when the oldest frame was sent: a
  // static screen holds one frame for minutes, and the burst that follows it fills the rest of the
  // pool at once. That burst is not a stall.
  assert(!stalled(0, full_at, kWindow));                          // not full: no window runs
  assert(!stalled(full_at, full_at, kWindow));                    // the instant it fills
  assert(!stalled(full_at, full_at + kWindow - 1, kWindow));      // one nanosecond short
  assert(stalled(full_at, full_at + kWindow, kWindow));           // a whole window: a stall
  assert(stalled(full_at, full_at + 60 * 1000 * kMs, kWindow));   // long past it: still one

  // A static frame held for ten minutes, then a burst that fills the pool: the oldest frame is
  // ancient, so an age rule would call it a stall at once. The window has only just started.
  const int64_t burst_at = full_at;
  assert(!stalled(burst_at, burst_at + 100 * kMs, kWindow));
  assert(stalled(burst_at, burst_at + kWindow, kWindow));

  // A delayed release fence: the app is slow, not gone. An image comes back inside the window, so
  // the window is dropped (0); a full pool later starts its own.
  assert(!stalled(0, burst_at + 3 * kMs, kWindow));
  assert(stalled(burst_at + 4 * kMs, burst_at + 4 * kMs + kWindow, kWindow));

  // A clock that went backwards is not a stall.
  assert(!stalled(full_at, full_at - kMs, kWindow));

  printf("display stall: a pool full for a whole window is what a stall is\n");
  return 0;
}
