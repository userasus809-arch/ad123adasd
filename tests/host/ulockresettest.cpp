// SPDX-License-Identifier: GPL-3.0-or-later

// Exercise the real private waiter table and reset entry point. Other reset
// services are inert here; no guest memory, process or firmware is required.
#include "../../kernel/bsd.cpp"
#include <cstdarg>
#include <cstdlib>

static std::atomic<bool> reset_waiting{false}, reset_finished{false};

namespace idroid {
void logf(const char*, ...) {}
namespace bsd_aio { void reset() {} }
namespace memobj { void reset_lock_after_fork() {} }
namespace vm { void reset_reclaim_lock_after_fork() {} }
}  // namespace idroid

extern "C" long __real_syscall(long, ...);
extern "C" long __wrap_syscall(long n, ...) {
  if (n != SYS_futex) _exit(90);
  va_list ap;
  va_start(ap, n);
  void* addr = va_arg(ap, void*);
  int op = va_arg(ap, int);
  int value = va_arg(ap, int);
  const timespec* timeout = va_arg(ap, const timespec*);
  void* addr2 = va_arg(ap, void*);
  int value3 = va_arg(ap, int);
  va_end(ap);
  if (addr == static_cast<void*>(&idroid::trap::g_ulock_waiters_lock) && op == FUTEX_WAIT_PRIVATE)
    reset_waiting.store(true, std::memory_order_release);
  return __real_syscall(n, addr, op, value, timeout, addr2, value3);
}

int main() {
  using namespace idroid;
  alarm(8);
  trap::g_ulock_waiters_lock.lock();
  trap::g_ulock_waiters.enter(0x1000);
  trap::g_ulock_waiters.enter(0x1000);
  pthread_t resetter;
  if (pthread_create(&resetter, nullptr, [](void*) -> void* {
        trap::reset_sync_after_fork();
        reset_finished.store(true, std::memory_order_release);
        return nullptr;
      }, nullptr)) return 1;
  // The syscall wrapper acknowledges the actual contended acquisition. Do
  // not infer it from a thread-start marker or an arbitrary scheduling sleep.
  for (int i = 0; i < 2000 && !reset_waiting.load(std::memory_order_acquire) &&
                          !reset_finished.load(std::memory_order_acquire); ++i) usleep(1000);
  bool serialized = reset_waiting.load(std::memory_order_acquire) &&
                    !reset_finished.load(std::memory_order_acquire) &&
                    trap::g_ulock_waiters.leave(0x1000) == 1;
  trap::g_ulock_waiters_lock.unlock();
  if (pthread_join(resetter, nullptr)) return 1;
  // leave() returns zero for both absence and a final waiter. Add a probe
  // first: an uncleared old waiter would now leave a nonzero count.
  trap::ulock_waiter_enter(0x1000);
  bool cleared = reset_finished.load(std::memory_order_acquire) &&
                 trap::ulock_waiter_leave(0x1000) == 0;
  trap::ulock_waiter_enter(0x2000);
  trap::ulock_waiter_enter(0x2000);
  cleared = cleared && trap::ulock_waiter_leave(0x2000) == 1 &&
                       trap::ulock_waiter_leave(0x2000) == 0;

  // A real fork must reconstruct the inherited held lock, without waiting
  // for its vanished owner, and must not clear the parent's private table.
  trap::g_ulock_waiters_lock.lock();
  trap::g_ulock_waiters.enter(0x3000);
  trap::g_ulock_waiters.enter(0x3000);
  pid_t child = fork();
  if (!child) {
    alarm(3);
    trap::reset_sync_after_fork();
    trap::ulock_waiter_enter(0x3000);
    if (trap::ulock_waiter_leave(0x3000) != 0) _exit(2);
    trap::ulock_waiter_enter(0x4000);
    _exit(trap::ulock_waiter_leave(0x4000) == 0 ? 0 : 3);
  }
  int status = 0;
  bool forked = child > 0 && waitpid(child, &status, 0) == child &&
                WIFEXITED(status) && WEXITSTATUS(status) == 0;
  forked = forked && trap::g_ulock_waiters.leave(0x3000) == 1 &&
                     trap::g_ulock_waiters.leave(0x3000) == 0;
  trap::g_ulock_waiters_lock.unlock();
  printf("%s same-process reset serializes with active waiter removal\n", serialized ? "ok" : "FAIL");
  printf("%s reset clears and reuses packed waiter counts\n", cleared ? "ok" : "FAIL");
  printf("%s fork-child reset replaces only its inherited held lock\n", forked ? "ok" : "FAIL");
  return serialized && cleared && forked ? 0 : 1;
}
