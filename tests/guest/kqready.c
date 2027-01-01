// SPDX-License-Identifier: GPL-3.0-or-later
// A descriptor that is ready when kevent is called is reported by that call: with a zero timeout
// (a poll), and for a level-triggered, an EV_CLEAR and an EV_DISPATCH registration alike; also
// where the queue watches a file besides, and where many descriptors of another queue are ready.
#include <fcntl.h>
#include <stdio.h>
#include <sys/event.h>
#include <unistd.h>

// More than one look at epoll takes in, whichever number that is.
enum { kOthers = 200 };

// A poll of one queue whose descriptor became ready after those of another, which nobody asks.
static int check_behind_others(void) {
  int other = kqueue(), kq = kqueue(), mine[2], pipes[kOthers][2];
  const struct timespec now = {0, 0};
  struct kevent add, ev;
  char b = 'x';
  int missed = 0;
  if (other < 0 || kq < 0 || pipe(mine)) return perror("others"), 1;
  EV_SET(&add, mine[0], EVFILT_READ, EV_ADD, 0, 0, NULL);
  if (kevent(kq, &add, 1, NULL, 0, NULL)) return perror("others"), 1;
  for (int i = 0; i < kOthers; ++i) {
    if (pipe(pipes[i])) return perror("others"), 1;
    EV_SET(&add, pipes[i][0], EVFILT_READ, EV_ADD, 0, 0, NULL);
    if (kevent(other, &add, 1, NULL, 0, NULL)) return perror("others"), 1;
  }
  for (int round = 0; round < 200; ++round) {
    for (int i = 0; i < kOthers; ++i)
      if (write(pipes[i][1], &b, 1) != 1) return perror("write"), 1;
    if (write(mine[1], &b, 1) != 1) return perror("write"), 1;
    if (kevent(kq, NULL, 0, &ev, 1, &now) != 1 || (int)ev.ident != mine[0]) ++missed;
    if (read(mine[0], &b, 1) != 1) return perror("read"), 1;
    for (int i = 0; i < kOthers; ++i)
      if (read(pipes[i][0], &b, 1) != 1) return perror("read"), 1;
    struct kevent rest[kOthers];
    if (kevent(other, NULL, 0, rest, kOthers, &now) != 0) ++missed;  // all drained; armed again
  }
  printf("behind others: missed %d of 200: %s\n", missed, missed ? "FAIL" : "ok");
  for (int i = 0; i < kOthers; ++i) close(pipes[i][0]), close(pipes[i][1]);
  close(mine[0]), close(mine[1]), close(kq), close(other);
  return missed != 0;
}

static int check(const char* name, unsigned short flags, const char* besides) {
  int kq = kqueue(), p[2], file = -1;
  if (kq < 0 || pipe(p)) return perror(name), 1;
  struct kevent add, ev;
  EV_SET(&add, p[0], EVFILT_READ, EV_ADD | flags, 0, 0, NULL);
  if (kevent(kq, &add, 1, NULL, 0, NULL)) return perror(name), 1;
  if (besides) {
    // At its end: watched, and with nothing to read.
    if ((file = open(besides, O_RDWR | O_CREAT | O_TRUNC, 0600)) < 0) return perror(besides), 1;
    unlink(besides);
    EV_SET(&add, file, EVFILT_READ, EV_ADD, 0, 0, NULL);
    if (kevent(kq, &add, 1, NULL, 0, NULL)) return perror("file"), 1;
  }
  const struct timespec now = {0, 0};
  char b = 'x';
  int missed = 0, stale = 0;
  for (int i = 0; i < 2000; ++i) {
    if (write(p[1], &b, 1) != 1) return perror("write"), 1;
    if (kevent(kq, NULL, 0, &ev, 1, &now) != 1 || (int)ev.ident != p[0] || ev.data != 1) ++missed;
    if (read(p[0], &b, 1) != 1) return perror("read"), 1;
    if (flags & EV_DISPATCH) {
      EV_SET(&add, p[0], EVFILT_READ, EV_ENABLE | EV_DISPATCH, 0, 0, NULL);
      if (kevent(kq, &add, 1, NULL, 0, NULL)) return perror("enable"), 1;
    }
    if (kevent(kq, NULL, 0, &ev, 1, &now) != 0) ++stale;  // drained: nothing to report
  }
  printf("%s: missed %d, stale %d of 2000: %s\n", name, missed, stale, missed || stale ? "FAIL" : "ok");
  close(p[0]);
  close(p[1]);
  close(kq);
  if (file >= 0) close(file);
  return missed || stale;
}

int main(void) {
  int bad = check("level", 0, NULL);
  bad |= check("clear", EV_CLEAR, NULL);
  bad |= check("dispatch", EV_DISPATCH, NULL);
  bad |= check("beside a file", 0, "/tmp/kqready");
  bad |= check_behind_others();
  puts(bad ? "FAIL" : "done");
  return bad;
}
