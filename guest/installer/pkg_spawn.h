// SPDX-License-Identifier: GPL-3.0-or-later
#ifndef IDROID_PKG_SPAWN_H
#define IDROID_PKG_SPAWN_H

#include <signal.h>
#include <spawn.h>

#ifdef __cplusplus
extern "C" {
#endif

// posix_spawn for a caller on a dispatch worker, which has almost every signal blocked: the child
// would keep that mask, and a shell that waits for SIGCHLD would wait for ever. It starts with none.
static inline int pkgSpawn(pid_t* pid, const char* path, const posix_spawn_file_actions_t* actions,
                           char* const argv[], char* const envp[]) {
  posix_spawnattr_t attr;
  int err = posix_spawnattr_init(&attr);
  if (err) return err;
  sigset_t none;
  sigemptyset(&none);
  err = posix_spawnattr_setsigmask(&attr, &none);
  if (!err) err = posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETSIGMASK);
  if (!err) err = posix_spawn(pid, path, actions, &attr, argv, envp);
  posix_spawnattr_destroy(&attr);
  return err;
}

#ifdef __cplusplus
}
#endif

#endif  // IDROID_PKG_SPAWN_H
