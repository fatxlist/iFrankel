// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Compatibility shim for building Darwin 27 guest/ABI tests on older Apple SDKs
// (e.g. Xcode 26.3 / iOS 26.2 SDK on GitHub macos-15 runners) that lack pipe2,
// dup3, and O_CLOFORK. On Darwin 27+ SDKs O_CLOFORK is already defined.
#if defined(__APPLE__) && !defined(O_CLOFORK)
#include <TargetConditionals.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <unistd.h>

#define O_CLOFORK 0x8000000

#if TARGET_OS_IPHONE
// Under ikernel, invoke Darwin 27 syscalls B_pipe2 (148) and B_dup3 (149) directly.
static inline int pipe2(int fildes[2], int flags) {
  register uint64_t x0 __asm__("x0") = (uint64_t)(uintptr_t)fildes;
  register uint64_t x1 __asm__("x1") = (uint64_t)(unsigned int)flags;
  register uint64_t x16 __asm__("x16") = 148;
  uint64_t carry = 0;
  __asm__ volatile(
      "svc #0x80\n"
      "cset %[c], cs\n"
      : "+r"(x0), "+r"(x1), [c] "=r"(carry)
      : "r"(x16)
      : "memory", "cc");
  if (carry) {
    errno = (int)x0;
    return -1;
  }
  fildes[0] = (int)x0;
  fildes[1] = (int)x1;
  return 0;
}

static inline int dup3(int oldfd, int newfd, int flags) {
  register uint64_t x0 __asm__("x0") = (uint64_t)(int64_t)oldfd;
  register uint64_t x1 __asm__("x1") = (uint64_t)(int64_t)newfd;
  register uint64_t x2 __asm__("x2") = (uint64_t)(unsigned int)flags;
  register uint64_t x16 __asm__("x16") = 149;
  uint64_t carry = 0;
  __asm__ volatile(
      "svc #0x80\n"
      "cset %[c], cs\n"
      : "+r"(x0), [c] "=r"(carry)
      : "r"(x1), "r"(x2), "r"(x16)
      : "memory", "cc");
  if (carry) {
    errno = (int)x0;
    return -1;
  }
  return (int)x0;
}
#else
// On macOS 15 XNU (scripts/test-abi.sh xnu), emulate pipe2/dup3 via pipe/dup2/fcntl.
static inline int pipe2(int fildes[2], int flags) {
  if (flags & ~(O_NONBLOCK | O_CLOEXEC | O_CLOFORK)) {
    errno = EINVAL;
    return -1;
  }
  if (pipe(fildes) != 0) return -1;
  if (flags & O_CLOEXEC) {
    if (fcntl(fildes[0], F_SETFD, FD_CLOEXEC) != 0 ||
        fcntl(fildes[1], F_SETFD, FD_CLOEXEC) != 0) {
      int err = errno;
      close(fildes[0]);
      close(fildes[1]);
      errno = err;
      return -1;
    }
  }
  if (flags & O_NONBLOCK) {
    int f0 = fcntl(fildes[0], F_GETFL);
    int f1 = fcntl(fildes[1], F_GETFL);
    if (f0 < 0 || f1 < 0 ||
        fcntl(fildes[0], F_SETFL, f0 | O_NONBLOCK) != 0 ||
        fcntl(fildes[1], F_SETFL, f1 | O_NONBLOCK) != 0) {
      int err = errno;
      close(fildes[0]);
      close(fildes[1]);
      errno = err;
      return -1;
    }
  }
  return 0;
}

static inline int dup3(int oldfd, int newfd, int flags) {
  if (oldfd == newfd || (flags & ~(O_CLOEXEC | O_CLOFORK))) {
    errno = EINVAL;
    return -1;
  }
  int r = dup2(oldfd, newfd);
  if (r < 0) return -1;
  if (flags & O_CLOEXEC) {
    if (fcntl(r, F_SETFD, FD_CLOEXEC) != 0) {
      int err = errno;
      close(r);
      errno = err;
      return -1;
    }
  }
  return r;
}
#endif
#endif
