// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the inherited tables directly, without production test hooks.
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cassert>
#include <cstdio>
#include <cstdlib>

#include "../../kernel/bsd.cpp"
#include "../../kernel/signals.cpp"

static int aio_resets, fork_resets, reclaim_resets;
void idroid::bsd_aio::reset() { ++aio_resets; }
void idroid::memobj::reset_lock_after_fork() { ++fork_resets; }
void idroid::vm::reset_reclaim_lock_after_fork() { ++reclaim_resets; }
void idroid::logf(const char*, ...) { std::abort(); }

using namespace idroid::trap;

// A store of the same value still makes a private copy after fork. Protect
// only pages wholly inside tables that need no writes; leave adjacent globals alone.
static void protect_tables(int prot) {
  const auto page = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
  auto protect = [&](auto& table) {
    const auto begin = reinterpret_cast<uintptr_t>(&table);
    const auto lo = (begin + page - 1) / page * page;
    const auto hi = (begin + sizeof table) / page * page;
    if (lo < hi && mprotect(reinterpret_cast<void*>(lo), hi - lo, prot)) std::abort();
  };
  protect(g_mutex_grants);
  protect(g_rw_queues);
  protect(idroid::g_live);
}

static void check_reset() {
  g_rw_lock.lock();
  g_rw_lock.unlock();
  for (auto& g : g_mutex_grants) assert(!g.addr && !g.grants);
  for (auto& q : g_rw_queues) assert(q == RwQueue{});
}

int main() {
  alarm(30);
  idroid::ThreadHost self{}, peer{};
  idroid::g_tls_th = &self;
  idroid::g_live[1] = &self;
  protect_tables(PROT_READ);
  reset_sync_after_fork();
  idroid::threads_retired_reset();
  protect_tables(PROT_READ | PROT_WRITE);
  idroid::g_live[idroid::kMaxLive - 1] = &peer;
  idroid::g_retired_lock.lock();
  unsigned char parent_retired_lock[sizeof idroid::g_retired_lock];
  memcpy(parent_retired_lock, &idroid::g_retired_lock, sizeof idroid::g_retired_lock);

  // A posted grant belongs to the parent, not the child using the same address.
  constexpr uint64_t addr = 0x4010;
  if (psynch_mutexdrop(addr).err) std::abort();
  // A fork can catch an update in progress. An address alone isn't a live bit.
  g_mutex_grants[0].grants = 5;
  g_mutex_grants[kMutexSlots - 1].addr = 1;
  RwWaiter waiter;
  g_rw_queues[0].first[1] = &waiter;
  g_rw_queues[1].prepost_count = 1;
  g_rw_queues[2].used_at = 123;
  g_rw_queues[3].next_seq = 0;
  g_rw_queues[kRwQueues - 1].addr = 3;
  g_rw_lock.lock();
  unsigned char parent_rw_lock[sizeof g_rw_lock];
  memcpy(parent_rw_lock, &g_rw_lock, sizeof g_rw_lock);
  pid_t child = fork();
  if (child < 0) std::abort();
  if (!child) {
    idroid::threads_retired_reset();
    idroid::g_retired_lock.lock();
    idroid::g_retired_lock.unlock();
    assert(idroid::g_live[1] == &self);
    assert(!idroid::g_live[idroid::kMaxLive - 1]);
    idroid::g_tls_th = nullptr;
    idroid::threads_retired_reset();
    assert(!idroid::g_live[1]);
    reset_sync_after_fork();
    check_reset();
    assert(aio_resets == 2 && fork_resets == 2 && reclaim_resets == 2);
    if (psynch_mutexdrop(addr).err || mutex_slot(addr)->grants != 1) std::abort();
    _exit(0);
  }
  int status;
  if (waitpid(child, &status, 0) != child || !WIFEXITED(status) || WEXITSTATUS(status)) std::abort();
  assert(!memcmp(parent_retired_lock, &idroid::g_retired_lock, sizeof idroid::g_retired_lock));
  assert(idroid::g_live[idroid::kMaxLive - 1] == &peer);
  assert(!memcmp(parent_rw_lock, &g_rw_lock, sizeof g_rw_lock));
  assert(g_rw_queues[0].first[1] == &waiter && g_mutex_grants[0].grants == 5);
  if (mutex_slot(addr)->grants != 1 || psynch_mutexwait(addr).err || mutex_slot(addr)->grants) std::abort();
  reset_sync_after_fork(false);
  check_reset();
  assert(aio_resets == 2 && fork_resets == 2 && reclaim_resets == 2);
  puts("psynch and live threads: clean pages untouched, child reset, parent intact, psynch exec cleared");
}
