#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the real present index fast gate and immediate-completion race on Actions."""
from pathlib import Path
import os
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = (ROOT / 'gpu/host/gpu-host.cpp').read_text()
OUT = ROOT / 'build/gpu-host-qa/present-completion'


def function(source, signature):
    start = source.index(signature)
    brace = source.index('{', start)
    depth, end = 1, brace + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


PREAMBLE = r'''
#include <atomic>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <map>
#include <mutex>
#include <thread>
#include <vector>
#include "reims_graphics_wire.h"
#include "RgfxSharedEventPorts.hpp"
using namespace std::chrono_literals;
bool g_surface_flow = false;
struct CountedMutex {
  std::mutex mutex;
  std::atomic<unsigned> locks{0};
  bool (*on_lock)(void*) = nullptr;
  void* context = nullptr;
  void lock() {
    ++locks;
    if (on_lock) on_lock(context);
    mutex.lock();
  }
  void unlock() { mutex.unlock(); }
};
template<class... Args> void say(const char*, Args...) {}
enum class CopyState : uint8_t { kPending, kDrawn, kRefused };
struct CopyWaiter { CopyState state = CopyState::kPending; std::condition_variable changed; };
struct SurfaceBlock { bool making = false, releasing = false; uint64_t offset = 0, cpu_gen = 0, serial = 0; };
struct Bytes { const void* data; size_t size; };
template<class T> Bytes bytes_of(const T& t) { return {&t, sizeof t}; }
'''

HOST = r'''
class Host {
 public:
  CountedMutex present_lock_, surface_lock_;
  std::map<uint64_t, uint32_t> presents_;
  std::map<uint64_t, CopyState> copies_;
  std::condition_variable copy_changed_;
  std::map<uint32_t, SurfaceBlock> surfaces_;
  std::atomic<uint64_t> hide_epoch_{0}, pending_present_first_{UINT64_MAX}, pending_present_last_{0};
  std::atomic<bool> present_posting_{false};
  uint32_t present_ids_ = 0;
  uint64_t seqno_ = 40, shown_seqno_ = 0;
  uint64_t shown_block_ = 0;
  uint32_t shown_surface_ = 0, refused_surface_ = 0, presents_refused_ = 0;
  std::function<void(uint64_t)> on_post;
  void post(Bytes, uint32_t, std::vector<uint8_t>*, uint64_t* seq, std::function<bool()>) {
    *seq = ++seqno_;
    if (on_post) on_post(*seq);
  }
'''

WORK = r'''
void completion_lock_work(bool gated) {
  Host h;
  { std::lock_guard<CountedMutex> hold(h.present_lock_); h.post_present(0); }
  const auto seq = h.shown_seqno_;
  h.present_lock_.locks = 0;
  for (uint64_t n = 0; n < 4096; ++n) assert(!h.present_answered(seq + n + 1, RGFX_STATUS_OK));
  const unsigned locks = h.present_lock_.locks;
  printf("ordinary completions=4096 present locks=%u (%s)\n", locks, gated ? "candidate" : "baseline");
  assert(locks == (gated ? 0u : 4096u) && "ordinary GPU completion must not acquire present_lock_");
  assert(h.presents_.size() == 1 && h.present_answered(seq, RGFX_STATUS_OK));
  assert(h.presents_.empty());
}
'''

TESTS = r'''
void issue(Host& h, uint32_t surface = 0) {
  std::lock_guard<CountedMutex> hold(h.present_lock_);
  h.post_present(surface);
}
void ordinary_completions_skip_present_lock() {
  Host h;
  assert(!h.present_answered(7, RGFX_STATUS_OK));
  assert(!h.present_answered(999999, RGFX_STATUS_OK));
  assert(h.present_lock_.locks == 0 && "ordinary GPU completion must not acquire present_lock_");
  issue(h);
  const auto seq = h.shown_seqno_;
  assert(h.present_lock_.locks == 1 && h.pending_present_first_ == seq && h.pending_present_last_ == seq);
  h.present_lock_.locks = 0;
  assert(!h.present_answered(seq - 1, RGFX_STATUS_OK));
  assert(!h.present_answered(seq + 1, RGFX_STATUS_OK));
  assert(h.present_lock_.locks == 0 && "completions outside the outstanding present interval skip the lock");
  assert(h.present_answered(seq, RGFX_STATUS_OK) && "indexed present completion must retain authoritative lookup");
  assert(h.presents_.empty() && h.pending_present_first_ == UINT64_MAX && h.pending_present_last_ == 0);
}
struct Race {
  std::mutex lock;
  std::condition_variable changed;
  bool entered = false, completed = false, recognized = false;
};
bool entered_present_lock(void* raw) {
  auto* race = static_cast<Race*>(raw);
  { std::lock_guard<std::mutex> hold(race->lock); race->entered = true; }
  race->changed.notify_all();
  return true;
}
void reply_can_race_publication_without_losing_index(bool existing = false) {
  Host h; Race race;
  if (existing) issue(h, 1);
  const auto old = h.shown_seqno_;
  std::thread response;
  h.on_post = [&](uint64_t seq) {
    h.present_lock_.on_lock = entered_present_lock;
    h.present_lock_.context = &race;
    response = std::thread([&, seq] {
      const bool recognized = h.present_answered(existing ? old : seq, RGFX_STATUS_OK);
      { std::lock_guard<std::mutex> hold(race.lock);
        race.completed = true; race.recognized = recognized; }
      race.changed.notify_all();
    });
    std::unique_lock<std::mutex> hold(race.lock);
    assert(race.changed.wait_for(hold, 3s, [&] { return race.entered || race.completed; }));
    assert(race.entered && !race.completed && "in-flight reply must wait until its present is indexed");
  };
  {
    std::lock_guard<CountedMutex> hold(h.present_lock_);
    h.post_present(0);
  }
  response.join();
  h.present_lock_.on_lock = nullptr;
  if (existing) assert(h.presents_.size() == 1 && h.present_answered(h.shown_seqno_, RGFX_STATUS_OK));
  assert(h.presents_.empty() && h.pending_present_first_ == UINT64_MAX);
  assert(race.completed && race.recognized);
}
void refusal_and_interleaved_range_preserve_map_semantics() {
  Host h;
  { std::lock_guard<CountedMutex> hold(h.present_lock_);
    h.presents_[10] = 1; h.presents_[30] = 2; h.publish_pending_present_range(); }
  h.present_lock_.locks = 0;
  assert(!h.present_answered(9, RGFX_STATUS_OK));
  assert(!h.present_answered(31, RGFX_STATUS_OK));
  assert(h.present_lock_.locks == 0);
  assert(!h.present_answered(20, RGFX_STATUS_OK));  // conservative range hit; exact map remains authoritative
  assert(h.present_lock_.locks == 1 && h.presents_.size() == 2);
  h.copies_.try_emplace(30);
  assert(h.present_answered(30, 1));
  assert(h.refused_surface_ == 2 && h.copies_.at(30) == CopyState::kRefused);
  assert(h.pending_present_first_ == 10 && h.pending_present_last_ == 10);
  assert(h.present_answered(10, RGFX_STATUS_OK) && h.presents_.empty());
}
void late_reply_keeps_new_surface_and_copy_lifetime() {
  Host h;
  h.surfaces_[1].offset = 111; h.surfaces_[2].offset = 222;
  issue(h, 1); const auto old = h.shown_seqno_;
  issue(h, 2); const auto current = h.shown_seqno_;
  h.copies_.try_emplace(current);
  assert(h.shown_block_ == 222);
  // The first caller timed out (no copy waiter). A late refusal of its old
  // present still retires that entry without clearing the newer shown block.
  assert(h.present_answered(old, 1));
  assert(h.shown_block_ == 222 && h.refused_surface_ == 1);
  assert(h.copies_.at(current) == CopyState::kPending);
  assert(h.present_answered(current, RGFX_STATUS_OK));
  assert(h.refused_surface_ == 0 && h.copies_.at(current) == CopyState::kPending);
  // COMPLETE does not manufacture a drawn notice; the existing IDCP path owns it.
  h.copies_.erase(current);
  h.present_lock_.locks = 0;
  assert(!h.present_answered(current, 1) && h.present_lock_.locks == 0);
  issue(h, 2); const auto refused = h.shown_seqno_;
  h.copies_.try_emplace(refused);
  assert(h.present_answered(refused, 1));
  assert(h.shown_block_ == 0 && h.refused_surface_ == 2);
  assert(h.copies_.at(refused) == CopyState::kRefused);
  issue(h, 0); const auto hidden = h.shown_seqno_;
  assert(h.shown_surface_ == 0 && h.present_answered(hidden, RGFX_STATUS_OK));
  issue(h, 2); const auto reused = h.shown_seqno_;
  assert(!h.present_answered(refused, 1));
  assert(h.shown_block_ == 222 && h.presents_.count(reused));
  assert(h.present_answered(reused, RGFX_STATUS_OK) && h.presents_.empty());
}
int main() {
  setbuf(stdout, nullptr);
  completion_lock_work(true);
  ordinary_completions_skip_present_lock();
  reply_can_race_publication_without_losing_index();
  reply_can_race_publication_without_losing_index(true);
  refusal_and_interleaved_range_preserve_map_semantics();
  late_reply_keeps_new_surface_and_copy_lifetime();
  puts("present completion: work, publication, interval, refusal, late/reused surface and hide passed");
}
'''


def harness(source, baseline=False):
    signatures = ['uint64_t post_present(', 'bool present_answered(']
    if not baseline:
        signatures += ['void publish_pending_present_range()']
    methods = '\n'.join(function(source, signature) for signature in signatures)
    methods = methods.replace('std::mutex', 'CountedMutex')
    tests = 'int main() { completion_lock_work(false); }' if baseline else TESTS
    return PREAMBLE + HOST + methods + '\n};\n' + WORK + tests


@unittest.skipUnless(os.environ.get('DISPLAY_PRESENT_RVG'),
                     'requires prepared pinned GPU headers; run focused GPU Host QA')
class PresentCompletion(unittest.TestCase):
    def run_harness(self, source, name, symptom=None, baseline=False):
        OUT.mkdir(parents=True, exist_ok=True)
        rvg = Path(os.environ['DISPLAY_PRESENT_RVG'])
        cpp, binary = OUT / f'{name}.cpp', OUT / name
        cpp.write_text(harness(source, baseline))
        subprocess.run([os.environ.get('CXX', 'c++'), '-std=c++17', '-O1', '-g', '-pthread',
                        '-fsanitize=address,undefined', '-fno-omit-frame-pointer', '-Wall', '-Wextra', '-Werror',
                        '-I', str(ROOT), '-I', str(rvg / 'crates/reims-vgpu-graphics/include'),
                        '-I', str(rvg / 'guest/kext/src'), str(cpp), '-o', str(binary)],
                       check=True, timeout=90)
        run = subprocess.run([str(binary)],
                             text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=15)
        (OUT / f'{name}.log').write_text(run.stdout)
        print(f'{name}: exit={run.returncode}\n{run.stdout[:1200]}', flush=True)
        if symptom:
            self.assertNotEqual(run.returncode, 0, 'broken completion guard unexpectedly passed')
            self.assertIn(symptom, run.stdout)
        else:
            self.assertEqual(run.returncode, 0, run.stdout)

    @unittest.skipUnless(os.environ.get('DISPLAY_PRESENT_BASELINE'), 'requires fixed baseline source')
    def test_production_methods_and_unoptimized_negative_control(self):
        baseline = Path(os.environ['DISPLAY_PRESENT_BASELINE']).read_text()
        self.run_harness(baseline, 'baseline', baseline=True)
        self.run_harness(SOURCE, 'candidate')
        old = SOURCE.replace(
            '    if (!present_posting_.load(std::memory_order_seq_cst) &&\n'
            '        (seqno < pending_present_first_.load(std::memory_order_seq_cst) ||\n'
            '         seqno > pending_present_last_.load(std::memory_order_seq_cst)))\n'
            '      return false;\n', '', 1)
        self.assertNotEqual(old, SOURCE)
        self.run_harness(old, 'old-gate', 'ordinary GPU completion must not acquire present_lock_')

    def test_missing_posting_guard_is_rejected(self):
        old = '    present_posting_.store(true, std::memory_order_seq_cst);'
        self.assertEqual(SOURCE.count(old), 1)
        self.run_harness(SOURCE.replace(old, '', 1), 'early-reply',
                         'in-flight reply must wait until its present is indexed')

    def test_missing_range_publication_is_rejected(self):
        old = '    presents_[seqno] = surface;\n    publish_pending_present_range();'
        self.assertEqual(SOURCE.count(old), 1)
        self.run_harness(SOURCE.replace(old, '    presents_[seqno] = surface;', 1),
                         'unindexed', 'h.presents_.size() == 1 && h.present_answered(seq, RGFX_STATUS_OK)')

    def test_missing_range_retirement_is_rejected(self):
        old = '    presents_.erase(it);\n    publish_pending_present_range();'
        self.assertEqual(SOURCE.count(old), 1)
        self.run_harness(SOURCE.replace(old, '    presents_.erase(it);', 1),
                         'unretired', 'h.presents_.empty() && h.pending_present_first_ == UINT64_MAX')


if __name__ == '__main__':
    unittest.main(verbosity=2)
