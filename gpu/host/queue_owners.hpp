// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <array>
#include <cassert>
#include <cstddef>
#include <cstdint>
#include <new>
#include <tuple>

namespace idroid {

// Host::lock_ protects the queues and both views. A Client's address, id and context
// are stable while it owns queues. Never retain a pointer into its moving queue vector.
template <class Client, std::size_t Capacity>
class QueueOwners {
 public:
  // Preserve clients_ order on interrupts, including when an older client gets
  // its first queue late. Neither hot path allocates or visits queue-less clients.
  auto begin() const { return clients_.begin(); }
  auto end() const { return begin() + size_; }

  // Check both indexes before changing the client. The queue vector is the
  // only allocation and its elements are trivially copyable. Once it succeeds,
  // publishing both pointers cannot fail.
  template <class Queue>
  [[nodiscard]] bool add(Client& c, const Queue& q) {
    const bool first = c.queues.empty();
    if ((first && size_ == Capacity) || c.queues.size() == c.queues.max_size()) return false;
    try {
      c.queues.push_back(q);
    } catch (const std::bad_alloc&) {
      return false;
    }
    if (first) {
      insert(clients_, c, by_id);
      insert(contexts_, c, by_context);
      ++size_;
    }
    return true;
  }

  void removed(Client& c) {
    if (!c.queues.empty()) return;
    erase(clients_, c, by_id);
    erase(contexts_, c, by_context);
    --size_;
  }

  bool still_runs(uint32_t context, uint64_t queue, uint64_t seqno) const {
    // Context numbers wrap. Keep the original first-match order even when
    // several clients have the same context or a queue create is still pending.
    auto it = contexts_.begin();
    const auto last = it + size_;
    if (size_ > 1)
      it = std::lower_bound(it, last, context,
                            [](const Client* c, uint32_t key) { return c->context < key; });
    for (; it != last && (*it)->context == context; ++it)
      for (const auto& q : (*it)->queues)
        if (q.create.obj_id == queue) return q.completed < seqno;
    return false;
  }

 private:
  using Index = std::array<Client*, Capacity>;

  template <class Less>
  void insert(Index& index, Client& c, Less less) {
    auto last = index.begin() + size_;
    auto pos = std::lower_bound(index.begin(), last, &c, less);
    std::move_backward(pos, last, last + 1);
    *pos = &c;
  }

  template <class Less>
  void erase(Index& index, Client& c, Less less) {
    auto last = index.begin() + size_;
    auto pos = std::lower_bound(index.begin(), last, &c, less);
    assert(pos != last && *pos == &c);
    std::move(pos + 1, last, pos);
    *(last - 1) = nullptr;
  }

  static bool by_id(const Client* a, const Client* b) { return a->id < b->id; }

  static bool by_context(const Client* a, const Client* b) {
    return std::tie(a->context, a->id) < std::tie(b->context, b->id);
  }

  Index clients_{}, contexts_{};
  std::size_t size_ = 0;
};

}  // namespace idroid
