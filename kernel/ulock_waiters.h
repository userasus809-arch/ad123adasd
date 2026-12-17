// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <cstdint>

namespace idroid::trap {

// Process-private unfair locks, under g_ulock_waiters_lock. XNU returns the
// remaining count: libplatform uses it to keep the "waiters" bit on unlock,
// and pthread_dependency_wait_np accepts only 0. Callers retain the address,
// never a slot, across the futex wait, so the active entries can stay packed.
class UlockWaiters {
 public:
  void enter(uint64_t addr) {
    for (int i = 0; i < used_; ++i) {
      if (slots_[i].addr == addr) {
        ++slots_[i].n;
        return;
      }
    }
    if (used_ < kCapacity) slots_[used_++] = {addr, 1};
  }

  int leave(uint64_t addr, bool counted = true) {
    for (int i = 0; i < used_; ++i) {
      if (slots_[i].addr != addr) continue;
      // A pre-exec waiter still needs to pass the wake to current sleepers.
      if (!counted) return slots_[i].n;
      int left = --slots_[i].n;
      if (!left) slots_[i] = slots_[--used_];
      return left;
    }
    return 0;
  }

  void clear() { used_ = 0; }

 private:
  static constexpr int kCapacity = 512;
  struct Slot {
    uint64_t addr;
    int32_t n;
  };
  Slot slots_[kCapacity];
  int used_ = 0;
};

}  // namespace idroid::trap
