// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the display's pace (kernel/frame_pace.h): how many refreshes after the one it
// asked for a swap's picture is shown, as the frames' way to the screen gets longer and shorter.
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>

#include "../../kernel/frame_pace.h"
#include "../../kernel/frame_phase.h"
#include "../../kernel/gpu_link.h"

namespace {

int failures;

void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

using idroid::FramePace;

constexpr uint64_t kMs = 1000000;
constexpr uint64_t k60 = 1000000000ull / 60, k120 = 1000000000ull / 120;
constexpr uint64_t kLead = 10 * kMs;

// Give each feedback record a distinct target. The fake host sends at a
// specified distance from the original latch. Presentation can be late even
// when the buffer was ready early.
struct Stream {
  FramePace pace;
  uint64_t period, beat = 1000000000ull;
  uint32_t swap = 0;
  explicit Stream(uint64_t p) : period(p) {}

  uint64_t issue() {
    beat += period;
    return pace.not_before(++swap, beat + period + kLead, beat, kLead, period);
  }
  void frame(uint64_t before, uint64_t copy, unsigned late = 0, bool feedback = true) {
    const auto target = issue() + period / 4;
    const auto sent = beat + period - before;
    const auto glass = target + late * period;
    pace.returned(swap, sent + copy);
    pace.shown(swap, glass, feedback ? glass - sent : 0, feedback ? copy : 0);
  }
};

}  // namespace

int main() {
  {
    using namespace idroid::gpulink;
    Shown out[kShownMax]{};
    for (unsigned flags : {0u, kTimeline, kRefresh, kTransit, kTimeline | kTransit, kRefresh | kTransit}) {
      const unsigned stride = shown_stride(flags);
      const unsigned count = (kScalars - 1) / stride;
      Reply rp{};
      rp.out[0] = count;
      rp.scalars_out = 1 + count * stride;
      for (unsigned i = 1; i < rp.scalars_out; ++i) rp.out[i] = i;
      const auto& last = out[count - 1];
      const unsigned start = 1 + (count - 1) * stride;
      check(read_shown(rp, out, kShownMax) == int(count) && last.swap == start &&
                last.glass_ns == start + 1 && last.lead_ns == start + 2 &&
                last.budget == (flags ? start + 3 : 0) &&
                last.delivery == ((flags & kTransit) ? start + 4 : 0),
            "decode a full batch of presentation feedback");
      --rp.scalars_out;
      check(read_shown(rp, out, kShownMax) == -1, "reject a truncated batch");
    }
    const uint64_t live_120 = pack_shown_budget(0, static_cast<int64_t>(k120));
    const uint64_t live_60 = pack_shown_budget(0, static_cast<int64_t>(k60));
    check(!shown_has_timeline(live_120) && shown_live_period_ns(live_120) == k120 &&
              (live_120 >> 32) > k120 + k120 / 20 && !shown_is_throttled(k120, live_120),
          "live 120 Hz budget stays invisible to old timeline checks and unthrottled");
    check(!shown_has_timeline(live_60) && shown_live_period_ns(live_60) == k60 &&
              shown_is_throttled(k120, live_60) && !shown_is_throttled(k60, live_60),
          "live 60 Hz budget flags throttling on a 120 Hz guest only");
    const uint64_t tl_120 = (k120 << 32) | static_cast<uint32_t>(static_cast<int32_t>(2 * kMs));
    check(pack_shown_budget(tl_120, static_cast<int64_t>(k120)) == tl_120 &&
              shown_has_timeline(tl_120) && !shown_is_throttled(k120, tl_120),
          "matching live refresh preserves timeline slack");
    const uint64_t capped_tl = pack_shown_budget(tl_120, static_cast<int64_t>(k60));
    check(!shown_has_timeline(capped_tl) && shown_live_period_ns(capped_tl) == k60 &&
              shown_is_throttled(k120, capped_tl),
          "slower live cap overrides stale timeline period and marks throttled");
    check(pack_shown_budget(0, 0) == 0 && !shown_has_timeline(0) && !shown_is_throttled(k120, 0),
          "unknown live refresh leaves budget empty");
    Reply rp{};
    rp.out[0] = kShownMax + 1;
    rp.scalars_out = kScalars;
    check(read_shown(rp, out, kShownMax) == -1, "reject an oversized count");
  }
  check(FramePace::most(k60) == 1, "at 60 Hz a picture is kept one refresh at most");
  check(FramePace::most(1000000000ull / 90) == 2, "at 90 Hz two");
  check(FramePace::most(k120) == 3, "at 120 Hz three: the same two sixtieths from the beat");
  check(FramePace::most(k120 + 20000) == 3, "a period a little over its nominal one is the same rate's");
  check(FramePace::most(1000000000ull / 240) == FramePace::kDeepest, "and no more than kDeepest");
  check(FramePace::most(1000000000ull / 50) == 0, "at 50 Hz none: a second refresh ends past the two sixtieths");
  check(FramePace::most(1000000000ull / 30) == 0, "nor at 30 Hz, where the refresh asked for is all of them");
  check(FramePace::most(1000000000ull / 24) == 0, "nor on a slower screen");
  check(FramePace::most(0) == 0, "no period, no pace");

  {
    FramePace pace;
    check(!pace.not_before(1, 50 * kMs, 40 * kMs, kLead, 0), "no period, no timing");
    check(!pace.not_before(2, 50 * kMs, 40 * kMs, 0, k60), "no latch lead, no timing");
    check(!pace.not_before(3, 0, 40 * kMs, kLead, k60), "untimed swap stays untimed");
    check(!pace.budget_ns(), "no device constant before the first sample");
  }
  for (const auto p : {k60, k120}) {
    Stream s(p);
    const auto first = s.issue();
    check(first == s.beat + p + kLead - p / 4, "quarter-period tolerance");
    for (int i = 0; i < 40; ++i) s.frame(p / 2, p / 16);
    check(!s.pace.later() && s.pace.budget_ns() == p / 16, "light delivery learns real transit");
    s.frame(p / 2, p, 1);
    check(!s.pace.later() && s.pace.budget_ns() == p / 16, "one stall cannot raise budget or depth");
    for (int i = 0; i < 8; ++i) s.frame(p / 2, p / 16);
    s.frame(p / 2, p / 16, 1);
    s.frame(p / 2, p / 16, 1);
    check(!s.pace.later(), "two misses are not enough");
    s.frame(p / 2, p / 16, 1);
    check(s.pace.later() == 1, "three late presentations add one refresh");
    for (int i = 0; i < 32; ++i) s.frame(p / 8, p / 16);
    check(s.pace.later() == 1, "borderline earlier deadlines retain the step");
    for (int i = 0; i < 15; ++i) s.frame(p / 2, p / 16);
    check(s.pace.later() == 1, "do not drop a step prematurely");
    s.frame(p / 2, p / 16);
    check(!s.pace.later(), "16 safe frames recover during motion");
    for (int i = 0; i < 40; ++i) s.frame(p / 4, p / 3);
    check(s.pace.budget_ns() == p / 3 && s.pace.later() == 1,
          "higher measured cost changes the predicted deadline");
    for (int i = 0; i < 6; ++i) s.frame(3 * p / 4, p / 4);
    s.beat += 4 * p;
    s.issue();
    check(!s.pace.later(), "ample headroom permits recovery at a pause");
    for (int i = 0; i < 40; ++i) s.frame(p / 2, p / 16, 0, false);
    check(!s.pace.budget_ns(), "old host replies never masquerade as transit");
    for (int i = 0; i < 3; ++i) s.frame(p / 2, p / 16, 1, false);
    check(s.pace.later() == 1, "old host still reports late presentations");
    for (int i = 0; i < 18; ++i) s.frame(p / 2, p / 16, 0, false);
    check(!s.pace.later(), "old host can recover with repeated early replies");
    for (int i = 0; i < 40; ++i) s.frame(p / 4, p / 8, 1);
    check(s.pace.later() == FramePace::most(p), "a sustained overload respects the cap");
    s.beat += 150 * p;
    s.issue();
    check(!s.pace.later() && !s.pace.budget_ns(), "a long idle expires the estimate and tier");
    for (int i = 0; i < 40; ++i) s.frame(p / 4, p / 8, 1);
    check(s.pace.later() == FramePace::most(p), "depth rises again after reset");
    s.beat += 500 * kMs;
    s.issue();
    check(!s.pace.later() && !s.pace.budget_ns(), "500 ms idle expires the estimate and tier");
  }
  {
    Stream s(k120);
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    check(s.pace.later() == 3, "120 Hz reaches three steps under persistent misses");
    // The first on-time frame shares the last late frame's presentation.
    s.frame(k120 / 2, k120 / 8);
    for (int i = 0; i < 15; ++i) s.frame(k120 / 2, k120 / 8);
    check(s.pace.later() == 3, "a repeated glass timestamp cannot count toward recovery");
    s.frame(k120 / 2, k120 / 8);
    check(s.pace.later() == 2, "recover one step per window");
    s.period = k60;
    s.issue();
    check(!s.pace.budget_ns() && !s.pace.later(), "rate switch discards old samples");
    s.pace.shown(s.swap - 1, s.beat + k60, kLead, kMs);
    check(!s.pace.budget_ns(), "stale rate feedback cannot retrain");
  }
  {
    Stream s(k60);
    const uint64_t glass = s.issue() + k60 / 4;
    s.pace.shown(s.swap + 1, glass, kLead, kMs);
    check(!s.pace.budget_ns(), "unknown swap ignored");
    s.pace.shown(s.swap, glass, kLead, kMs);
    s.pace.shown(s.swap, glass + k60, kLead, 2 * kMs);
    check(s.pace.budget_ns() == kMs, "duplicate feedback ignored");
    s.issue();
    s.pace.shown(s.swap, glass + k60, kMs, kLead);
    check(s.pace.budget_ns() == kMs, "invalid timing order ignored");
    for (int i = 0; i < 3; ++i) {
      const auto target = s.issue() + k60 / 4;
      s.pace.shown(s.swap, target, kLead + 3 * kMs, kMs, true, -1);
    }
    check(s.pace.later() == 1, "timeline deadlines also report sustained pressure");
  }
  {
    Stream s(k120);
    // Queue six frames before any feedback comes back. The last three
    // still target the old depth when the first three trigger a step.
    uint64_t targets[6];
    for (auto& t : targets) t = s.issue() + k120 / 4;
    for (unsigned i = 0; i < 6; ++i)
      s.pace.shown(i + 1, targets[i], kLead + k120 / 2, k120 / 8, true, -1);
    check(s.pace.later() == 1, "in-flight feedback cannot force a second step");
    s.beat += 4 * k120;
    s.issue();
    check(s.pace.later() == 1, "a pause alone does not prove there is headroom");
  }
  {
    // A1: 120 Hz overload drives later_ to 3, then 100 ms Home Screen spare
    // updates (4 * period <= gap < kIdleResetNs) accumulate spare_ across gaps
    // and step later_ smoothly down 3 -> 2 -> 1 -> 0 while keeping budget_ns().
    Stream s(k120);
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    check(s.pace.later() == 3 && s.pace.budget_ns() == k120 / 8,
          "120 Hz overload drives later to 3");
    for (int i = 0; i < 4; ++i) {
      s.beat += 100 * kMs - k120;
      s.frame(k120 / 2, k120 / 8);
    }
    check(s.pace.later() == 3, "four 100 ms spare updates accumulate before next gap step");
    s.beat += 100 * kMs - k120;
    s.frame(k120 / 2, k120 / 8);
    check(s.pace.later() == 2, "5th 100 ms spare update steps later down from 3 to 2");
    for (int i = 0; i < 4; ++i) {
      s.beat += 100 * kMs - k120;
      s.frame(k120 / 2, k120 / 8);
    }
    check(s.pace.later() == 1, "9th 100 ms spare update steps later down from 2 to 1");
    for (int i = 0; i < 4; ++i) {
      s.beat += 100 * kMs - k120;
      s.frame(k120 / 2, k120 / 8);
    }
    check(!s.pace.later() && s.pace.budget_ns() == k120 / 8,
          "13th 100 ms spare update recovers later to 0 without discarding transit budget");
    for (int i = 0; i < 20; ++i) {
      s.beat += 100 * kMs - k120;
      s.frame(k120 / 2, k120 / 8);
    }
    check(!s.pace.later(), "continued 100 ms spare updates stay at 0");

    // Re-overload, then verify a single gap >= kIdleResetNs still resets immediately.
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    check(s.pace.later() == 3, "re-overload returns later to 3");
    s.beat += FramePace::kIdleResetNs - k120;
    s.issue();
    check(!s.pace.later() && !s.pace.budget_ns(),
          "a single gap >= kIdleResetNs resets later and budget to 0");
  }
  {
    // Sustained GPU overload (at 120 Hz, 20 Hz, and 100 ms sparse cadence, or
    // tight non-spare headroom) must never falsely step down or oscillate.
    Stream s(k120);
    bool oscillated = false;
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    check(s.pace.later() == 3, "initial 120 Hz overload reaches later 3");
    for (int i = 0; i < 64; ++i) {
      s.frame(k120 / 4, k120 / 3, 1);
      if (s.pace.later() != 3) oscillated = true;
    }
    for (int i = 0; i < 64; ++i) {
      // On time at later == 3, but room == k120 < k120 + reserve: needs tier 3.
      s.frame(0, 2 * k120);
      if (s.pace.later() != 3) oscillated = true;
    }
    for (int i = 0; i < 32; ++i) {
      // 20 fps (50 ms gap >= 4 * k120) sustained heavy GPU misses.
      s.beat += 50 * kMs - k120;
      s.frame(k120 / 4, k120 / 3, 1);
      if (s.pace.later() != 3) oscillated = true;
    }
    for (int i = 0; i < 32; ++i) {
      // 100 ms sparse cadence where every 4th frame misses before 4 spare frames accrue.
      s.beat += 100 * kMs - k120;
      if (i % 4 == 3)
        s.frame(k120 / 4, k120 / 3, 1);
      else
        s.frame(k120 / 2, k120 / 8);
      if (s.pace.later() != 3) oscillated = true;
    }
    check(!oscillated && s.pace.later() == 3,
          "sustained or recurring overload never falsely steps down or oscillates");
  }
  {
    // N5 bug #1: throttle reset (120 -> 60 -> 120) and period switch cleanly
    // clear later_, budget_ns(), and in-flight pending swaps so resumed 120 Hz
    // frames are not held +25 ms.
    Stream s(k120);
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    const uint32_t stale_swap = s.swap + 1;
    const uint64_t poisoned_not_before = s.issue();
    check(s.pace.later() == 3 && s.pace.budget_ns() == k120 / 8 &&
              poisoned_not_before == s.beat + k120 + kLead + 3 * k120 - k120 / 4,
          "pre-reset poisoned state holds swaps by +3 refreshes");
    s.pace.reset();
    check(!s.pace.later() && !s.pace.budget_ns(),
          "throttle reset clears later and transit budget");
    s.pace.shown(stale_swap, s.beat + 2 * k60, k60, k120 / 4, true, -1);
    check(!s.pace.later() && !s.pace.budget_ns(),
          "stale pre-throttle feedback after reset cannot retrain or raise later");
    const uint64_t clean_not_before = s.issue();
    check(!s.pace.later() && clean_not_before == s.beat + k120 + kLead - k120 / 4,
          "first 120 Hz swap after throttle reset has zero extra hold");
  }
  {
    Stream s(k60);
    for (int i = 0; i < 9; ++i) {
      const auto glass = s.issue() + k60 / 4;
      s.pace.shown(s.swap, glass, kLead + k60 / 2, k60 / 8, true, i % 4 ? kMs : -1);
    }
    check(!s.pace.later(), "misses outside the last six frames expire");
    const auto glass = s.issue() + k60 / 4;
    s.pace.shown(s.swap, glass, kLead + k60 / 2, k60 / 8, true, -1);
    check(s.pace.later() == 1, "three nonconsecutive misses in six frames raise depth");
  }
  {
    Stream s(1000000000ull / 30);
    for (int i = 0; i < 50; ++i) s.frame(kMs, 2 * kMs, 1);
    check(s.pace.later() == 0, "a slow screen never adds delay");
  }

  // Closed loop: if only W of lead is needed, the spare time is L-W.
  for (uint64_t period : {k60, k120}) {
    idroid::FramePhase phase;
    const uint64_t measured = period * 9 / 10;
    uint64_t now = 1000000000;
    auto frame = [&](int64_t needed, bool valid = true) {
      now += period;
      const int64_t slack = int64_t(phase.lead(measured)) - needed;
      phase.observe(now, period, measured, slack, valid);
    };
    for (int i = 0; i < 31; ++i) frame(period / 5);
    check(phase.lead(measured) == measured, "phase waits for a full window");
    frame(period / 5);
    check(phase.lead(measured) == measured - period / 12, "first phase step is bounded");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    const uint64_t steady = phase.lead(measured);
    check(steady >= period / 4 && steady <= period / 2, "slack moves the beat later with a margin");
    for (uint64_t stamp : {now, now - period}) {
      auto copy = phase;
      copy.observe(stamp, period, measured, 0, true);
      check(copy.lead(measured) == steady, "duplicate or stale feedback keeps the learned phase");
    }
    frame(period);
    for (int i = 0; i < 40; ++i) frame(period / 5);
    check(phase.lead(measured) == steady, "one spike cannot hold the phase back");
    now += period * 10;
    frame(period / 5);
    check(phase.lead(measured) == steady, "a short idle retains the learned phase");
    for (int i = 0; i < 64; ++i) frame(i % 2 ? period / 3 : period / 12);
    check(phase.lead(measured) > steady, "jitter adds headroom");
    for (int i = 0; i < 64; ++i) frame(period * 4 / 5);
    check(phase.lead(measured) >= period * 4 / 5 && phase.lead(measured) <= measured,
          "a sustained heavier load increases lead up to the measured ceiling");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    for (int i = 0; i < 32; ++i) frame(0, false);
    check(phase.lead(measured) == measured, "missing or mismatched timelines restore the measured lead");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    phase.observe(now + period, period / 2, measured / 2, 0, true);
    check(phase.lead(measured / 2) == measured / 2, "refresh change discards the old phase");
  }

  printf("%s\n", failures ? "FAILED" : "done");
  return failures ? 1 : 0;
}
