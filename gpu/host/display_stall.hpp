// SPDX-License-Identifier: GPL-3.0-or-later

// When a full frame pool counts as stalled: the app has stopped saying it is done with the frames
// the host sent it. The host holds every frame until the app releases it (kernel/display_link.h,
// 'IDRL') and has only so many images, so an app that goes quiet with all of them held stops the
// reader's thread for good, and with it every frame the guest presents: the picture stands still
// until the app is restarted.
//
// A full pool is not by itself a stall. A static screen legitimately holds one frame for minutes,
// and a burst right after it fills the rest, so the age of the oldest frame says nothing: the clock
// that matters runs from when the pool became full, and an image coming back stops it.
//
// This only decides when to say so. Taking a frame back would hand it to a live producer with no
// release fence, and the guest could draw into an image SurfaceFlinger has not finished reading;
// that is the buffer ownership contract's business (gpu/host/display_out.hpp, the disconnect path),
// not this file's.
#pragma once

#include <cstdint>

namespace idroid::display_stall {

// Whether the pool has been full for a whole window at `now_ns`. `full_since_ns` is when the pool
// was first seen full and has stayed full (0: not full, so no window is running).
inline bool stalled(int64_t full_since_ns, int64_t now_ns, int64_t window_ns) {
  return full_since_ns != 0 && now_ns >= full_since_ns && now_ns - full_since_ns >= window_ns;
}

}  // namespace idroid::display_stall
