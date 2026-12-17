# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise actual per-present waits, copied notices and refusal/late-ack paths."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = (ROOT / 'gpu/host/gpu-host.cpp').read_text()


def between(source, first, last):
    start = source.index(first)
    return source[start:source.index(last, start)]


def function(source, signature):
    start = source.index(signature)
    opening = source.index('{', start)
    end, depth = opening + 1, 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


def program(source):
    state = between(source, '  enum class CopyState : uint8_t', '  uint32_t present_ids_')
    state = state.replace('std::condition_variable', 'CountedCv')
    wait = between(source, '    auto pending = copies_.try_emplace(seqno).first;', '    if (frame) {')
    wait = wait.replace('    auto& copy = pending->second;', '    auto& copy = pending->second;\n    copy.changed.sequence = seqno;')
    notice = between(source, '          if (h.type == kPresentCopied) {', '\n          if (h.type == RGFX_EVT_COMPLETE)')
    notice = notice.replace('            continue;', '            return;')
    refused = function(source, '  bool present_answered(')
    return PREAMBLE + state + WAIT_START + wait + WAIT_END + notice + NOTICE_END + refused + TESTS


PREAMBLE = r"""
#include <atomic>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <map>
#include <mutex>
#include <thread>
#include <vector>
using namespace std::chrono_literals;
static std::atomic<unsigned> notifications{0}, entered{0};
static std::vector<uint64_t> notified;
static std::condition_variable ready;
struct CountedCv {
  std::condition_variable cv;
  uint64_t sequence=0;
  void notify_one() { ++notifications; notified.push_back(sequence); cv.notify_one(); }
  void notify_all() { ++notifications; notified.push_back(sequence); cv.notify_all(); }
  template<class Predicate> void wait_for(std::unique_lock<std::mutex>& hold,
      std::chrono::milliseconds timeout, Predicate predicate) {
    ++entered; ready.notify_all();
    cv.wait_for(hold,timeout,predicate);
  }
};
constexpr uint32_t RGFX_STATUS_OK=0, kPresentCopied=77;
constexpr unsigned kPresentDrawnMs=1500; // fixture seam; production deadline is unchanged
#define VERBOSE(...) ((void)0)
template<class... Args> void say(const char*, Args...) {}
struct Host {
  std::map<uint64_t,uint32_t> presents_;
  uint64_t shown_seqno_=0, shown_block_=0;
  uint32_t refused_surface_=0;
  unsigned presents_refused_=0;
  unsigned flushed=0;
  void flush_control() { ++flushed; }
"""
WAIT_START = r"""
  unsigned wait(uint64_t seqno) {
    std::unique_lock<std::mutex> hold(present_lock_);
"""
WAIT_END = r"""
    copies_.erase(pending);
    return static_cast<unsigned>(state);
  }
  void notice(uint64_t seqno) {
    struct { uint32_t type; uint64_t seqno; } h{kPresentCopied,seqno};
"""
NOTICE_END = r"""
  }
"""
TESTS = r"""
};
int main() {
  Host h;
  std::vector<std::thread> waiters;
  std::vector<unsigned> results(8,99);
  for(unsigned i=0;i<8;++i) waiters.emplace_back([&,i]{results[i]=h.wait(i+1);});
  {
    std::unique_lock<std::mutex> hold(h.present_lock_);
    assert(ready.wait_for(hold,3s,[]{return entered.load()==8;}));
    assert(h.copies_.size()==8);
  }
  h.notice(99);
  assert(notifications==0 && h.flushed==0);
  h.notice(2);
  assert(notifications==1 && h.flushed==1 && "one copied sequence must notify only its own waiter");
  assert(notified==std::vector<uint64_t>({2}) && "a copied notice must signal its exact sequence");
  h.presents_[3]=44;
  assert(h.present_answered(3,9));
  assert(notifications==2 && h.refused_surface_==44);
  assert(notified==std::vector<uint64_t>({2,3}) && "a refusal must signal its exact sequence");
  h.presents_[4]=7;
  assert(h.present_answered(4,RGFX_STATUS_OK));
  {
    std::lock_guard<std::mutex> hold(h.present_lock_);
    const auto outstanding=h.copies_.find(4);
    assert(outstanding!=h.copies_.end() && outstanding->second.state==Host::CopyState::kPending && notifications==2 &&
           "successful COMPLETE must leave a registered copy waiter pending");
  }
  for(unsigned i=1;i<=8;++i) if(i!=2 && i!=3) h.notice(i);
  for(auto& thread:waiters) thread.join();
  assert(h.copies_.empty() && notifications==8);
  for(unsigned i=0;i<8;++i) assert(results[i]==static_cast<unsigned>(i==2 ? Host::CopyState::kRefused : Host::CopyState::kDrawn));
  h.notice(2); // late notice after caller erased the node
  h.presents_[2]=1;
  assert(h.present_answered(2,9));
  assert(notifications==8);
  h.presents_[10]=1;
  assert(h.present_answered(10,RGFX_STATUS_OK));
  assert(notifications==8); // successful COMPLETE is not a copied notice
  assert(h.wait(100)==static_cast<unsigned>(Host::CopyState::kPending));
  h.notice(100); // timeout followed by a late draw cannot use a retired node
  assert(notifications==8);
  std::puts("8 pending presents: 1 copied/refused sequence => 1 targeted notification; late/unknown => 0");
}
"""


class PresentWaiters(unittest.TestCase):
    def run_fixture(self, source, negative=False, assertion=None):
        with tempfile.TemporaryDirectory() as temporary:
            binary = str(Path(temporary) / 'present-waiters')
            subprocess.run([os.environ.get('CXX', 'c++'), '-x', 'c++', '-std=c++17',
                            '-O1', '-g', '-UNDEBUG', '-pthread', '-Wall', '-Wextra', '-Werror',
                            '-fsanitize=address,undefined', '-fno-omit-frame-pointer', '-', '-o', binary],
                           input=program(source), text=True, check=True, timeout=90)
            result = subprocess.run([binary], text=True, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, timeout=15)
            if negative:
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn(assertion or 'one copied sequence must notify only its own waiter', result.stdout)
            else:
                self.assertEqual(result.returncode, 0, result.stdout)
                print(result.stdout.strip())

    def test_real_wait_notice_refusal_and_retirement(self):
        self.run_fixture(SOURCE)

    def test_wrong_sequence_notification_is_detected(self):
        needle = '                pending->second.changed.notify_one();'
        self.assertEqual(SOURCE.count(needle), 1)
        self.run_fixture(SOURCE.replace(needle,
            '                copies_.begin()->second.changed.notify_one();', 1),
            negative=True, assertion='a copied notice must signal its exact sequence')

    def test_successful_complete_is_not_a_copy_notice(self):
        needle = '    if (status == RGFX_STATUS_OK) {'
        original = function(SOURCE, '  bool present_answered(')
        self.assertEqual(original.count(needle), 1)
        wrong = needle + '\n      if (auto p = copies_.find(seqno); p != copies_.end()) { p->second.state = CopyState::kDrawn; p->second.changed.notify_one(); }'
        mutated = SOURCE.replace(original, original.replace(needle, wrong, 1), 1)
        self.run_fixture(mutated, negative=True,
                         assertion='successful COMPLETE must leave a registered copy waiter pending')

    def test_broadcast_regression_is_detected(self):
        needle = '                pending->second.changed.notify_one();'
        self.assertEqual(SOURCE.count(needle), 1)
        mutated = SOURCE.replace(needle,
            '                for (auto& entry : copies_) entry.second.changed.notify_one();', 1)
        self.run_fixture(mutated, negative=True)


if __name__ == '__main__':
    unittest.main()
