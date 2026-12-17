// SPDX-License-Identifier: GPL-3.0-or-later

// Host test verifying that kevent's timer_main thread sleeps with zero periodic
// wakeups when no EVFILT_TIMER, active workloop, or NECP route watch is armed,
// while still firing timers, workloop watchdog recovery, and NECP route ticks.
#include <dirent.h>
#include <pthread.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <cerrno>
#include <unistd.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>

#include "../../kernel/commpage.h"
#include "../../kernel/darwin.h"
#include "../../kernel/ipc.h"
#include "../../kernel/kevent.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/signals.h"
#include "../../kernel/threads.h"
#include "../../kernel/trap.h"

namespace idroid {

ThreadHost* current_thread() { return nullptr; }

static std::atomic<int> created_helpers{0}, failed_helpers{0};
static thread_local int failed_on_thread = 0;
static std::atomic<bool> fail_helpers{false}, fail_every_helper{false};
static std::atomic<bool> stall_failed_helper{false}, stalled_helper{false}, release_failed_helper{false};
using HostStart = void* (*)(void*);
static std::atomic<HostStart> failed_start{nullptr};
int create_host_thread(pthread_t* t, const pthread_attr_t* attr, void* (*main)(void*), void* arg) {
  if (fail_helpers.load()) {
    if (fail_every_helper.load()) { ++failed_helpers; ++failed_on_thread; return EAGAIN; }
    HostStart expected = nullptr;
    failed_start.compare_exchange_strong(expected, main);
    if (failed_start.load() == main) {
      if (stall_failed_helper.load()) {
        stalled_helper.store(true, std::memory_order_release);
        while (!release_failed_helper.load(std::memory_order_acquire)) usleep(1000);
      }
      ++failed_helpers;
      ++failed_on_thread;
      return EAGAIN;
    }
  }
  int error = pthread_create(t, attr, main, arg);
  if (!error) ++created_helpers;
  return error;
}

namespace ipc {
bool peek(uint32_t, uint32_t*, uint32_t*) { return false; }
uint64_t receive_into(uint32_t, uint64_t, uint64_t, uint32_t, uint32_t*, uint32_t*, bool*) { return 0; }
void set_ready_hook(uint32_t, ReadyHook, uint64_t) {}
void set_ready_batch_hook(ReadyBatchHook) {}
void clear_ready_hook(uint32_t, uint64_t) {}
}  // namespace ipc

namespace proc {
static std::atomic<uint32_t> g_proc_events{0};
static std::atomic<uint32_t> g_child_scans{0}, g_execs{0};
static bool count_failure_batch;
static int proc_batch_attempts, signal_batch_attempts;
static int32_t test_pid = 100;
int32_t self_pid() { return test_pid; }
std::atomic<uint32_t>* events_word() { return &g_proc_events; }
void post_signal(int32_t, int) {}
static std::atomic<uint32_t> test_signals{0};
uint32_t signal_posts(int32_t, int) { return test_signals.load(); }
void set_signal_watched(bool) {}
uint32_t watch_signal(int32_t) {
  if (count_failure_batch) signal_batch_attempts = failed_on_thread;
  return test_signals.load();
}
bool event_state(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status) {
  if (pid < 101 || pid > 118) return false;
  if (count_failure_batch && pid == 118) proc_batch_attempts = failed_on_thread;
  *execs = g_execs.load();
  *forks = 0;
  *exited = false;
  *status = 0;
  return true;
}
bool poll_children() {
  ++g_child_scans;
  return false;
}
}  // namespace proc

namespace threads {
static std::atomic<int> g_wl_requests{0};
static std::atomic<uint64_t> g_last_wl_id{0};
void kevent_request(bool) {}
void workloop_request(uint64_t id, int32_t) {
  g_last_wl_id.store(id, std::memory_order_release);
  g_wl_requests.fetch_add(1, std::memory_order_acq_rel);
}
}  // namespace threads

namespace trap {
static std::atomic<bool> g_necp_watch{false};
static std::atomic<int> g_necp_ticks{0};
bool necp_has_route_watch() { return g_necp_watch.load(std::memory_order_acquire); }
void necp_route_event() {}
void necp_route_tick() { g_necp_ticks.fetch_add(1, std::memory_order_acq_rel); }
bool icmp_poll_err_is_readable(int) { return false; }
}  // namespace trap

}  // namespace idroid

namespace {

int failures;

void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

uint64_t total_other_thread_vcs() {
  const int self = static_cast<int>(syscall(SYS_gettid));
  DIR* d = opendir("/proc/self/task");
  if (!d) return 0;
  uint64_t sum = 0;
  while (dirent* e = readdir(d)) {
    int tid = atoi(e->d_name);
    if (tid <= 0 || tid == self) continue;
    char path[64];
    snprintf(path, sizeof path, "/proc/self/task/%d/status", tid);
    FILE* f = fopen(path, "r");
    if (!f) continue;
    char line[256];
    while (fgets(line, sizeof line, f)) {
      unsigned long long v = 0;
      if (sscanf(line, "voluntary_ctxt_switches:\t%llu", &v) == 1) {
        sum += v;
        break;
      }
    }
    fclose(f);
  }
  closedir(d);
  return sum;
}

void sleep_ms(int ms) {
  struct timespec ts = {ms / 1000, (ms % 1000) * 1000000L};
  nanosleep(&ts, nullptr);
}

// Darwin struct kevent64_s (48 bytes) for kevent64 (syscall 369).
struct Kevent64 {
  uint64_t ident;
  int16_t filter;
  uint16_t flags;
  uint32_t fflags;
  int64_t data;
  uint64_t udata;
  uint64_t ext[2];
};

// Darwin struct kevent_qos_s (72 bytes) for kevent_id (syscall 374).
struct KeventQos {
  uint64_t ident;
  int16_t filter;
  uint16_t flags;
  int32_t qos;
  uint64_t udata;
  uint32_t fflags;
  uint32_t xflags;
  int64_t data;
  uint64_t ext[4];
};

struct DarwinTimespec {
  int64_t sec;
  int64_t nsec;
};

}  // namespace

// Isolate helper counts and reset controls from the older idle/wakeup checks.
// Failure keeps subscriptions registered; retry is tested across 18 PROC watches,
// without relying on or changing worker receipt capacity.
void lazy_watcher(bool init, bool signal = false) {
  using namespace idroid;
  pid_t child = fork();
  if (!child) {
    alarm(12);
    kevent::reset_after_fork();  // the fixture itself is a real fork
    proc::test_pid = init ? 1 : 100;
    auto queue = kevent::kqueue_create();
    if (queue.err || created_helpers.load() != (init ? 3 : 2)) _exit(1);
    if (init) _exit(0);
    if (signal) {
      trap::Ctx ctx{};
      Kevent64 watch{12, -6, 1, 0, 0, 0, {}}, event{};
      uint64_t args[8] = {queue.v0, reinterpret_cast<uint64_t>(&watch), 1, 0, 0, 0, 0, 0};
      auto added = kevent::kevent(ctx, 369, args);
      ++proc::test_signals;
      ++proc::g_proc_events;
      shm::wake_all(&proc::g_proc_events);
      DarwinTimespec timeout{2, 0};
      args[2] = 0;
      args[3] = reinterpret_cast<uint64_t>(&event);
      args[4] = 1;
      args[6] = reinterpret_cast<uint64_t>(&timeout);
      auto delivered = kevent::kevent(ctx, 369, args);
      _exit(!added.err && !delivered.err && delivered.v0 == 1 && event.ident == 12 &&
            event.filter == -6 && event.data == 1 && created_helpers.load() == 3 ? 0 : 8);
    }
    // A real fork discards inherited helper state and preserves the newer mmap
    // table reset. The guest pid double intentionally remains unchanged.
    pid_t reset_child = fork();
    if (!reset_child) {
      created_helpers.store(0);
      kevent::reset_after_fork();
      auto q = kevent::kqueue_create();
      _exit(!q.err && created_helpers.load() == 2 ? 0 : 2);
    }
    int status;
    if (waitpid(reset_child, &status, 0) != reset_child || !WIFEXITED(status) || WEXITSTATUS(status)) _exit(3);
    fail_helpers.store(true);
    trap::Ctx ctx{};
    Kevent64 watch[20]{};
    for (unsigned i = 0; i < 18; ++i)
      watch[i] = {101 + i, -5, 1, 0x20000000, 0, 0, {}}; // PROC / NOTE_EXEC
    watch[18] = {12, -6, 1, 0, 0, 0, {}};
    watch[19] = {13, -6, 1, 0, 0, 0, {}};
    proc::count_failure_batch = true;
    uint64_t args[8] = {queue.v0, reinterpret_cast<uint64_t>(watch), 20, 0, 0, 0, 0, 0};
    auto added = kevent::kevent(ctx, 369, args);
    proc::count_failure_batch = false;
    // Snapshot under the collector lock: an independently scheduled, due
    // timer retry after this call returns is legitimate, not a batch retry.
    if (added.err || created_helpers.load() != 2 || proc::proc_batch_attempts != 1 ||
        proc::signal_batch_attempts != 1) {
      fprintf(stderr, "watcher failure batch: PROC=%d SIGNAL=%d, expected 1/1\n",
              proc::proc_batch_attempts, proc::signal_batch_attempts);
      _exit(4);
    }
    proc::g_execs.fetch_add(1);
    fail_helpers.store(false);  // only the original failure notification starts retry
    Kevent64 event{};
    DarwinTimespec timeout{2, 0};
    args[2] = 0;
    args[3] = reinterpret_cast<uint64_t>(&event);
    args[4] = 1;
    args[6] = reinterpret_cast<uint64_t>(&timeout);
    uint32_t seen = 0;
    for (unsigned i = 0; i < 18; ++i) {
      auto r = kevent::kevent(ctx, 369, args);
      if (r.err || r.v0 != 1 || event.ident < 101 || event.ident > 118 ||
          !(event.fflags & 0x20000000)) _exit(5);
      seen |= 1u << (event.ident - 101);
    }
    if (seen != (1u << 18) - 1 || created_helpers.load() != 3) _exit(6);
    // A real fork after demand must discard an inherited active startup claim.
    pid_t active_child = fork();
    if (!active_child) {
      created_helpers.store(0);
      kevent::reset_after_fork();
      auto q = kevent::kqueue_create();
      if (q.err || created_helpers.load() != 2) _exit(9);
      proc::g_child_scans.store(0);
      kevent::watch_processes();
      for (int i = 0; i < 2000 && (proc::g_child_scans.load() == 0 || created_helpers.load() < 3); ++i) sleep_ms(1);
      _exit(created_helpers.load() == 3 && proc::g_child_scans.load() > 0 ? 0 : 11);
    }
    if (waitpid(active_child, &status, 0) != active_child || !WIFEXITED(status) || WEXITSTATUS(status)) _exit(10);
    // Same-process reset retains the already-live timer and process watcher.
    sleep_ms(50);
    kevent::reset_after_fork();
    auto after = kevent::kqueue_create();
    _exit(!after.err && created_helpers.load() == 4 ? 0 : 7);
  }
  int status = 0;
  bool ok = child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status);
  if (!ok) fprintf(stderr, "lazy watcher fixture: init=%d signal=%d child_status=%#x\n", init, signal, status);
  check(ok, init ? "PID 1 retains its pressure watcher" : signal ? "first signal demand starts its watcher" :
                  "leaf omits watcher; real fork, failed-start retry and exec retention work");
}

// First child demand can precede any kqueue/timer. Coalesce its failures,
// then let initial timer startup recover it without an extra explicit wake.
void early_watcher_demand(bool republish) {
  using namespace idroid;
  pid_t child = fork();
  if (!child) {
    alarm(8);
    kevent::reset_after_fork();
    fail_helpers.store(true);
    fail_every_helper.store(republish);
    kevent::watch_processes();
    if (failed_on_thread != (republish ? 2 : 1) || created_helpers.load() != (republish ? 0 : 1)) _exit(1);
    fail_helpers.store(false);
    fail_every_helper.store(false);
    if (republish) {
      // Both initial helpers failed. With no retry service, later child
      // publication must still be able to recover the failed request.
      kevent::watch_processes();
      for (int i = 0; i < 200 && proc::g_child_scans.load() == 0; ++i) sleep_ms(1);
      if (created_helpers.load() != 1 || proc::g_child_scans.load() == 0) _exit(3);
    }
    auto q = kevent::kqueue_create();
    for (int i = 0; i < 2000 && (proc::g_child_scans.load() == 0 || created_helpers.load() < 3); ++i) sleep_ms(1);
    _exit(!q.err && created_helpers.load() == 3 && proc::g_child_scans.load() > 0 ? 0 : 2);
  }
  int status = 0;
  bool ok = child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status);
  check(ok, republish ? "demand before timer startup can recover on later publication" :
                        "failed early demand recovers when the timer first starts");
}

// kevent_id applies subscriptions before start_threads. A failed process
// watcher must create one retry timer and coalesce the remaining registrations.
void early_subscription_batch(bool prior_publication = false, bool overlap = false) {
  using namespace idroid;
  pid_t child = fork();
  if (!child) {
    alarm(8);
    kevent::reset_after_fork();
    fail_helpers.store(true);
    pthread_t publisher{};
    if (overlap) {
      stall_failed_helper.store(true);
      if (pthread_create(&publisher, nullptr, [](void*) -> void* {
            kevent::watch_processes();
            return nullptr;
          }, nullptr)) _exit(7);
      for (int i = 0; i < 2000 && !stalled_helper.load(std::memory_order_acquire); ++i) sleep_ms(1);
      if (!stalled_helper.load(std::memory_order_acquire)) _exit(8);
    }
    if (prior_publication) {
      kevent::watch_processes();
      // Deliberately permit a legitimate timer retry before registration.
      // Only this caller's failures measure synchronous coalescing.
      for (int i = 0; i < 2000 && failed_helpers.load() < 2; ++i) sleep_ms(1);
      if (failed_helpers.load() < 2 || failed_on_thread != 1 || created_helpers.load() != 1) _exit(6);
    }
    proc::count_failure_batch = true;
    KeventQos watches[20]{};
    for (unsigned i = 0; i < 18; ++i)
      watches[i] = {101 + i, -5, 1, 0x400, 0, 0x20000000, 0, 0, {}};
    watches[18] = {12, -6, 1, 0x400, 0, 0, 0, 0, {}};
    watches[19] = {13, -6, 1, 0x400, 0, 0, 0, 0, {}};
    trap::Ctx ctx{};
    constexpr uint64_t id = 0x7700;
    uint64_t args[8] = {id, reinterpret_cast<uint64_t>(watches), 20, 0, 0, 0, 0, 0};
    auto registered = kevent::kevent(ctx, 375, args);
    proc::count_failure_batch = false;
    const int attempts = overlap ? 0 : 1;
    if (registered.err || proc::proc_batch_attempts != attempts || proc::signal_batch_attempts != attempts) {
      fprintf(stderr, "pre-timer subscription attempts: PROC=%d SIGNAL=%d, expected 1/1\n",
              proc::proc_batch_attempts, proc::signal_batch_attempts);
      _exit(1);
    }
    const int requests = threads::g_wl_requests.load();
    proc::g_execs.fetch_add(1);
    fail_helpers.store(false);
    if (overlap) {
      release_failed_helper.store(true, std::memory_order_release);
      if (pthread_join(publisher, nullptr)) _exit(9);
    }
    // poll_children precedes knote activation; the worker request is issued
    // under g_lock, so waiting for it also orders the subsequent collection.
    for (int i = 0; i < 2000 && (created_helpers.load() < 2 || threads::g_wl_requests.load() <= requests); ++i) sleep_ms(1);
    if (created_helpers.load() != 2 || threads::g_wl_requests.load() <= requests) _exit(2);
    struct { uint64_t id; KeventQos events[16]; } batch{};
    uint64_t left = 0;
    uint32_t seen = 0;
    for (int round = 0; round < 2; ++round) {
      int n = kevent::workloop_collect(id, 0, 0, reinterpret_cast<uint64_t>(batch.events),
                                      0, 0, &left, round != 0, 0x203);
      if (n != (round ? 2 : 16)) _exit(3);
      for (int i = 0; i < n; ++i) {
        const auto& e = batch.events[i];
        if (e.ident < 101 || e.ident > 118 || !(e.fflags & 0x20000000)) _exit(4);
        seen |= 1u << (e.ident - 101);
      }
    }
    _exit(seen == (1u << 18) - 1 ? 0 : 5);
  }
  int status = 0;
  const bool ok = child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status);
  if (!ok) fprintf(stderr, "early subscription child_status=%#x\n", status);
  check(ok, overlap ? "overlapping child startup failure does not strand workloop subscriptions" :
            prior_publication ? "failed early child publication does not strand workloop subscriptions" :
                                "pre-timer workloop subscriptions coalesce failure and retain the same events");
}

int main(int argc, char** argv) {
  early_subscription_batch();
  early_subscription_batch(true);
  early_subscription_batch(false, true);
  early_watcher_demand(false);
  early_watcher_demand(true);
  if (argc == 2 && !strcmp(argv[1], "--retry-only")) {
    lazy_watcher(false);
    lazy_watcher(true);
    lazy_watcher(false, true);
    return failures ? 1 : 0;
  }
  lazy_watcher(false);
  lazy_watcher(true);
  lazy_watcher(false, true);
  if (argc == 2 && !strcmp(argv[1], "--lazy-only")) return failures ? 1 : 0;
  using namespace idroid;
  // 1. Start kevent threads with no timers, workloops, or NECP watch.
  auto kq_res = kevent::kqueue_create();
  check(kq_res.err == 0 && kq_res.v0 > 0, "kqueue_create succeeds");
  const uint64_t kq = kq_res.v0;

  // Give helper threads time to settle into their initial waits.
  sleep_ms(150);
  const uint64_t vcs0 = total_other_thread_vcs();
  sleep_ms(2200);
  const uint64_t vcs1 = total_other_thread_vcs();
  check(vcs1 == vcs0, "idle kevent helper threads perform zero wakeups over 2.2 s");
  if (vcs1 != vcs0) printf("  observed delta vcs = %llu\n", (unsigned long long)(vcs1 - vcs0));

  // 2. Arm a one-shot 50 ms EVFILT_TIMER and confirm it wakes timer_main and fires.
  Kevent64 ch{};
  ch.ident = 42;
  ch.filter = -7;   // EVFILT_TIMER
  ch.flags = 0x11;  // EV_ADD | EV_ONESHOT
  ch.data = 50;     // 50 ms
  Kevent64 out{};
  DarwinTimespec to{1, 0};
  trap::Ctx ctx{};
  uint64_t args[8] = {kq, reinterpret_cast<uint64_t>(&ch), 1, reinterpret_cast<uint64_t>(&out), 1, 0,
                      reinterpret_cast<uint64_t>(&to), 0};
  auto ev_res = kevent::kevent(ctx, 369, args);
  check(ev_res.err == 0 && ev_res.v0 == 1 && out.ident == 42, "one-shot EVFILT_TIMER wakes sleeping timer_main");

  // Confirm helper threads return to zero wakeups once the one-shot timer has fired.
  sleep_ms(150);
  const uint64_t vcs2 = total_other_thread_vcs();
  sleep_ms(1500);
  const uint64_t vcs3 = total_other_thread_vcs();
  check(vcs3 == vcs2, "timer_main returns to zero wakeups after one-shot timer completes");
  if (vcs3 != vcs2) printf("  observed delta vcs = %llu\n", (unsigned long long)(vcs3 - vcs2));

  // A disabled repeating timer accumulates expirations without keeping
  // timer_main awake. Enabling it must also restart future deliveries.
  ch.flags = 0x49;  // EV_ADD | EV_DISABLE | EV_RECEIPT
  ch.data = 5;      // 5 ms
  auto added_timer = kevent::kevent(ctx, 369, args);
  check(!added_timer.err && added_timer.v0 == 1 && out.flags == (ch.flags | 0x4000) && !out.data, "disabled timer added");
  sleep_ms(100);
  const uint64_t parked = total_other_thread_vcs();
  sleep_ms(200);
  check(total_other_thread_vcs() == parked, "disabled periodic timer stays idle after first expiry");
  ch.flags = 4;  // EV_ENABLE
  auto resumed = kevent::kevent(ctx, 369, args);
  check(!resumed.err && resumed.v0 == 1 && out.ident == 42 && out.data >= 40, "disabled periods accumulated");
  args[2] = 0;
  auto future = kevent::kevent(ctx, 369, args);
  check(!future.err && future.v0 == 1 && out.ident == 42 && out.data > 0, "periodic timer resumes");
  args[2] = 1;
  ch.flags = 0x42;  // EV_DELETE | EV_RECEIPT
  auto deleted_timer = kevent::kevent(ctx, 369, args);
  check(!deleted_timer.err && deleted_timer.v0 == 1 && out.flags == (ch.flags | 0x4000) && !out.data, "timer deleted");

  // 3. Verify normal workloop dispatch arms the watchdog and disarms once the workloop drains.
  KeventQos wl{};
  wl.ident = 1;
  wl.filter = -10;   // EVFILT_USER
  wl.flags = 0x11;   // EV_ADD | EV_ONESHOT
  wl.fflags = 0x01000000;  // NOTE_TRIGGER
  uint8_t list_buf[16 * 72 + 16] = {};
  uint8_t data_buf[256] = {};
  uint64_t data_left = 0;
  // Trigger event on workloop 0x1000 via kevent_id (syscall 375), then drain via workloop_collect.
  int before_req = threads::g_wl_requests.load();
  uint64_t wl_args[8] = {0x1000, reinterpret_cast<uint64_t>(&wl), 1, 0, 0, 0, 0, 0};
  auto wl_res = kevent::kevent(ctx, 375, wl_args);
  check(wl_res.err == 0 && threads::g_wl_requests.load() > before_req, "workloop event requests a worker");
  int collected = kevent::workloop_collect(0x1000, 0, 0, reinterpret_cast<uint64_t>(list_buf + 8),
                                           reinterpret_cast<uint64_t>(data_buf), sizeof data_buf,
                                           &data_left, false, 0x203);
  check(collected == 1, "workloop_collect drains the triggered event");
  int collected2 = kevent::workloop_collect(0x1000, 0, 0, reinterpret_cast<uint64_t>(list_buf + 8),
                                            reinterpret_cast<uint64_t>(data_buf), sizeof data_buf,
                                            &data_left, true, 0x203);
  check(collected2 == 0, "workloop_collect marks workloop idle on empty return");
  // Wait > 1 s for watchdog pass to observe idle workloop and disarm, then verify 0 wakeups.
  sleep_ms(1300);
  const uint64_t vcs4 = total_other_thread_vcs();
  sleep_ms(1500);
  const uint64_t vcs5 = total_other_thread_vcs();
  check(vcs5 == vcs4, "watchdog disarms after workloop becomes idle");
  if (vcs5 != vcs4) printf("  observed delta vcs = %llu\n", (unsigned long long)(vcs5 - vcs4));

  // 4. Verify NECP route watch wakes timer_main for periodic tick and stops when cleared.
  int ticks0 = trap::g_necp_ticks.load();
  trap::g_necp_watch.store(true, std::memory_order_release);
  kevent::watch_network(-1);
  sleep_ms(3300);
  int ticks1 = trap::g_necp_ticks.load();
  check(ticks1 > ticks0, "NECP route watch still ticks when active");
  trap::g_necp_watch.store(false, std::memory_order_release);
  sleep_ms(3200);
  int ticks2 = trap::g_necp_ticks.load();
  check(ticks2 == ticks1, "NECP route tick stops once route watch clears");

  // 5. A leaf process ignores foreign process events until the first EVFILT_PROC.
  shm::wake_all(&proc::g_proc_events);
  sleep_ms(50);
  check(proc::g_child_scans.load() == 0, "foreign process event does not wake an unused process watcher");
  Kevent64 watch{}, event{};
  watch.ident = 101;
  watch.filter = -5;          // EVFILT_PROC
  watch.flags = 0x41;         // EV_ADD | EV_RECEIPT
  watch.fflags = 0x20000000;  // NOTE_EXEC
  uint64_t proc_args[8] = {kq, reinterpret_cast<uint64_t>(&watch), 1, reinterpret_cast<uint64_t>(&event), 1, 0,
                           reinterpret_cast<uint64_t>(&to), 0};
  auto added = kevent::kevent(ctx, 369, proc_args);
  check(!added.err && added.v0 == 1 && (event.flags & 0x4000) && !event.data, "EVFILT_PROC registered");
  // Send immediately: the watcher may still be switching from the local to the shared futex.
  ++proc::g_execs;
  shm::wake_all(&proc::g_proc_events);
  proc_args[1] = proc_args[2] = 0;
  auto note = kevent::kevent(ctx, 369, proc_args);
  check(!note.err && note.v0 == 1 && event.ident == watch.ident && event.fflags == watch.fflags &&
            !(event.flags & 0x4000),
        "first EVFILT_PROC delivers NOTE_EXEC");

  // 6. One-shot epoll registration shared by two filters. Delivering WRITE
  // must rearm the other watch without another kevent change from the guest.
  // SOCK sees the connection too, but only subscribes to the later peer FIN.
  for (bool sock : {false, true}) {
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, pair) != 0) {
      check(false, "create socket pair");
      continue;
    }
    Kevent64 changes[2]{};
    for (auto& c : changes) {
      c.ident = pair[0];
      c.flags = 0x81;  // EV_ADD | EV_DISPATCH: no rearm on collection
    }
    changes[0].filter = sock ? -13 : -1;  // EVFILT_SOCK or EVFILT_READ
    changes[0].fflags = sock ? 2 : 0;     // SOCKEV_READCLOSED
    changes[1].filter = -2;               // EVFILT_WRITE
    uint64_t fd_args[8] = {kq, reinterpret_cast<uint64_t>(changes), 2, reinterpret_cast<uint64_t>(&event), 1,
                           0, reinterpret_cast<uint64_t>(&to), 0};
    auto writable = kevent::kevent(ctx, 369, fd_args);
    check(!writable.err && writable.v0 == 1 && event.ident == changes[1].ident &&
              event.filter == -2 && !(event.flags & 0x4000), "WRITE fires first");
    check(sock ? shutdown(pair[1], SHUT_WR) == 0 : write(pair[1], "x", 1) == 1, "signal peer");
    fd_args[1] = fd_args[2] = 0;
    auto next = kevent::kevent(ctx, 369, fd_args);
    check(!next.err && next.v0 == 1 && event.ident == changes[0].ident && event.filter == changes[0].filter &&
              !(event.flags & 0x4000) && (sock ? event.fflags == 2 : event.data == 1),
          sock ? "SOCK still reports peer FIN after WRITE" : "READ still reports data after WRITE");
    kevent::fd_closed(pair[0]);
    close(pair[0]);
    close(pair[1]);
  }

  int endpoints[2];
  if (pipe(endpoints)) return 1;
  {
    kevent::FdReplacement replacing(endpoints[0]);
    KeventQos read_watch{};
    read_watch.ident = endpoints[0];
    read_watch.filter = -1;  // EVFILT_READ
    read_watch.flags = 1;  // EV_ADD
    uint64_t workq[8] = {0, reinterpret_cast<uint64_t>(&read_watch), 1, 0, 0, 0, 0, 0x20};
    auto add = kevent::kevent(ctx, 374, workq);
    check(add.err == 9, "workqueue registration reports EBADF during replacement");
  }
  close(endpoints[0]);
  close(endpoints[1]);
  return failures ? 1 : 0;
}
