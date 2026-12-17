// SPDX-License-Identifier: GPL-3.0-or-later
// Run with --bench for three ABBA rounds of 100,000 operations per batch.
// Active means a client holds a queue, even if the queue is idle.
#include "../../gpu/host/queue_owners.hpp"

#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <random>
#include <vector>

namespace {

struct Queue {
  struct { uint64_t obj_id; } create;
  uint64_t completed;
};

struct Client {
  uint64_t id;
  uint32_t context;
  std::vector<Queue> queues;
};

struct State {
  std::map<uint64_t, std::unique_ptr<Client>> clients;
  idroid::QueueOwners<Client, 1024> owners;

  Client& open(uint64_t id, uint32_t context) {
    auto& c = clients[id];
    if (!c) c = std::make_unique<Client>(Client{id, context, {}});
    return *c;
  }

  void add(Client& c, uint64_t local, uint64_t completed) {
    if (!owners.add(c, Queue{{(uint64_t{c.context} << 40) | local}, completed})) std::abort();
  }

  // Original Host::still_runs at 9d8a3f3.
  bool scan(uint64_t queue, uint64_t seqno) const {
    for (const auto& entry : clients) {
      const auto& c = entry.second;
      if (c->context != queue >> 40) continue;
      for (const auto& q : c->queues)
        if (q.create.obj_id == queue) return q.completed < seqno;
    }
    return false;
  }

  void check() const {
    auto current = owners.begin();
    for (const auto& entry : clients) {
      const auto& c = entry.second;
      if (c->queues.empty()) continue;
      assert(current != owners.end() && *current == c.get());
      ++current;
      for (const auto& q : c->queues) {
        const auto id = q.create.obj_id;
        for (auto seq : {q.completed, q.completed + 1})
          assert(owners.still_runs(c->context, id, seq) == scan(id, seq));
      }
    }
    assert(current == owners.end());
  }
};

void failure() {
  auto check = [](bool ok) { if (!ok) std::abort(); };
  struct Queues : std::vector<Queue> {
    bool fail = false;
    void push_back(const Queue& q) {
      if (fail) throw std::bad_alloc();
      std::vector<Queue>::push_back(q);
    }
  };
  struct Owner {
    uint64_t id;
    uint32_t context;
    Queues queues;
  } a{3, 1, {}}, b{2, 2, {}}, c{1, 3, {}};
  idroid::QueueOwners<Owner, 2> owners;
  const Queue q{{42}, 1};
  check(owners.add(a, q));
  b.queues.fail = true;
  check(!owners.add(b, q));
  check(b.queues.empty() && !owners.still_runs(2, 42, 2));
  check(owners.end() - owners.begin() == 1 && *owners.begin() == &a);
  check(owners.still_runs(1, 42, 2));

  b.queues.fail = false;
  check(owners.add(b, q));
  check(!owners.add(c, q) && c.queues.empty());
  check(!owners.still_runs(3, 42, 2));
  b.queues.fail = true;
  check(!owners.add(b, q) && b.queues.size() == 1);
  check(owners.still_runs(2, 42, 2));
  check(owners.add(a, q));  // an existing client needs no new index slot
  b.queues.clear();
  owners.removed(b);
  check(owners.add(c, q));
  check(*owners.begin() == &c && owners.still_runs(3, 42, 2));
  check(!owners.still_runs(2, 42, 2) && owners.still_runs(1, 42, 2));
}

void lifecycle() {
  State s;
  assert(!s.owners.still_runs(1, uint64_t{1} << 40, 1));
  std::mt19937 random(12345);
  for (unsigned step = 0; step < 12000; ++step) {
    // Frequent wrap, out-of-order first use, duplicate creates and address reuse.
    auto& c = s.open(random() % 24, 1 + random() % 7);
    const auto op = random() % 8;
    if (c.queues.empty() || op < 3) {
      s.add(c, random() % 5, random());
    } else if (op == 3) {
      ++c.queues[random() % c.queues.size()].completed;
    } else if (op < 6) {
      // Destroy or failed QueueCreate. The device could have completed work
      // before replying to the create, so the new queue is already visible.
      c.queues.erase(c.queues.begin() + random() % c.queues.size());
      s.owners.removed(c);
    } else if (op == 6) {
      // A block release can take several queues at once.
      auto end = std::remove_if(c.queues.begin(), c.queues.end(),
                                [](const Queue& q) { return q.create.obj_id % 2; });
      if (end != c.queues.end()) {
        c.queues.erase(end, c.queues.end());
        s.owners.removed(c);
      }
    } else {
      std::vector<Queue> detached;
      detached.swap(c.queues);
      s.owners.removed(c);
      const auto id = c.id;
      s.clients.erase(id);
    }
    s.check();
    const uint64_t id = (uint64_t{random() % 9} << 40) | (random() % 6);
    assert(s.owners.still_runs(id >> 40, id, 1) == s.scan(id, 1));
  }
}

// Isolate the client walk and writer lookup. No driver or wait time is included.
template <bool Indexed>
uint64_t walk(const State& s) {
  uint64_t sum = 0;
  auto visit = [&](const Client& c) {
    for (const auto& q : c.queues) sum += static_cast<const volatile Queue&>(q).completed;
  };
  if constexpr (Indexed) {
    for (auto* c : s.owners) visit(*c);
  } else {
    for (const auto& entry : s.clients) visit(*entry.second);
  }
  return sum;
}

// Include the cost paid when a client loses its last queue and gets one back.
// Reuse capacity on both sides. The two indexes never change on ordinary submits.
template <bool Indexed>
__attribute__((noinline)) uint64_t churn(State& s, Client& c) {
  auto q = c.queues.back();
  c.queues.pop_back();
  if constexpr (Indexed) s.owners.removed(c);
  if constexpr (Indexed) {
    if (!s.owners.add(c, q)) std::abort();
  } else {
    c.queues.push_back(q);
  }
  return c.queues.back().completed;
}

enum Work { kWalk, kLookup, kChurn };

template <bool Indexed, Work work>
double batch(State& s, unsigned active, unsigned stride, uint64_t& result) {
  using namespace std::chrono;
  constexpr unsigned count = 100000;
  uint64_t sum = 0;
  auto& middle = *s.clients.at(1 + s.clients.size() / 2);
  auto start = steady_clock::now();
  for (unsigned i = 0; i < count; ++i) {
    if constexpr (work == kChurn) {
      sum += churn<Indexed>(s, middle);
    } else if constexpr (work == kLookup) {
      const uint32_t context = (1 + i % active) * stride;
      const auto id = (uint64_t{context} << 40) | 1;
      sum += Indexed ? s.owners.still_runs(context, id, i) : s.scan(id, i);
    } else {
      sum += walk<Indexed>(s);
    }
  }
  result = sum;
  return duration<double, std::nano>(steady_clock::now() - start).count() / count;
}

template <Work work>
void bench(unsigned total, unsigned active) {
  State s;
  for (unsigned id = 1; id <= total; ++id) {
    auto& c = s.open(id, id);
    if (id % (total / active) == 0) s.add(c, 1, id);
  }
  std::vector<double> a, b;
  for (int repeat = 0; repeat < 3; ++repeat) {
    uint64_t old, next;
    a.push_back(batch<false, work>(s, active, total / active, old));
    b.push_back(batch<true, work>(s, active, total / active, next));
    assert(old == next);
    b.push_back(batch<true, work>(s, active, total / active, next));
    a.push_back(batch<false, work>(s, active, total / active, old));
    assert(old == next);
  }
  s.check();
  std::sort(a.begin(), a.end());
  std::sort(b.begin(), b.end());
  std::printf("%s %u/%u active, median / slowest ns: %.2f / %.2f -> %.2f / %.2f\n",
              work == kLookup ? "lookup" : work == kWalk ? "walk" : "churn", active, total,
              (a[2] + a[3]) / 2, a.back(), (b[2] + b[3]) / 2, b.back());
}

}  // namespace

int main(int argc, char** argv) {
  failure();
  lifecycle();
  if (argc == 2 && !std::strcmp(argv[1], "--bench")) {
    for (unsigned total : {1u, 8u, 64u}) {
      for (unsigned active : {1u, 8u, 64u}) {
        if (active > total) continue;
        bench<kWalk>(total, active);
        bench<kLookup>(total, active);
        if (active == total) bench<kChurn>(total, active);
      }
    }
  }
}
