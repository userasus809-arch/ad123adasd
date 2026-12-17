# SPDX-License-Identifier: GPL-3.0-or-later
"""Owned short-reply rotation with current batched service, seed and deferred paths."""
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


def program(source):
    capture = between(source, '          const auto* record =', '          consumed_ += h.size;')
    donate = between(source, '        auto pending = waiters_.try_emplace(', '\n      }\n      publish_ring0();')
    recycle = between(source, '            for (auto& msg : pending_replies) {\n              msg.bytes.clear();', '\n            pending_replies.clear();')
    submit = between(source, '      case kRgfxAccelMethodSubmit: {', '      case kRgfxAccelMethodTakeAnswers:')
    limit = between(submit, '        const size_t n = std::min<size_t>({reply.size(), rq.struct_out_max, kLifecycleReplyMax});', '\n        return kIOReturnSuccess;')
    assert 'it->second.reply.swap(msg.bytes);' in source
    assert 'auto& reply = struct_out;' in submit
    drop = between(source, '        if (reply_scratch.capacity() > kLifecycleReplyMax)',
                   '\n        if (copied) {')
    code = PREAMBLE + capture + CAPTURE_END + donate + DONATE_END + '{\n' + drop + '\n}\n' + recycle + RECYCLE_END + limit + TESTS
    return code.replace('std::vector<uint8_t>', 'ByteVector')


PREAMBLE = r"""
#include <algorithm>
#include <cassert>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <type_traits>
#include <random>
#include <utility>
#include <vector>
static bool counting = false;
static unsigned allocations = 0;
template<class T> struct CountingAllocator {
  using value_type = T;
  using is_always_equal = std::true_type;
  CountingAllocator() noexcept = default;
  template<class U> CountingAllocator(const CountingAllocator<U>&) noexcept {}
  T* allocate(std::size_t n) {
    if (counting && std::is_same_v<T,unsigned char>) ++allocations;
    return std::allocator<T>{}.allocate(n);
  }
  void deallocate(T* p, std::size_t n) noexcept { std::allocator<T>{}.deallocate(p,n); }
  template<class U> bool operator==(const CountingAllocator<U>&) const noexcept { return true; }
  template<class U> bool operator!=(const CountingAllocator<U>&) const noexcept { return false; }
};
using ByteVector = std::vector<unsigned char,CountingAllocator<unsigned char>>;
constexpr size_t kLifecycleReplyMax = 128;
constexpr uint32_t RGFX_EVT_COMPLETE = 1, RGFX_MSG_PAD = 2, kPresentCopied = 3;
struct RgfxMsgHeader { uint32_t type, size; uint64_t seqno; };
struct RgfxComplete { RgfxMsgHeader header; uint32_t status, pad; };
struct PendingReply { uint64_t seqno; uint32_t type; std::vector<uint8_t> bytes; };
struct Waiter {
  std::vector<uint8_t> reply;
  explicit Waiter(uint32_t, uint32_t, bool, uint32_t) {}
};
struct Host {
  std::vector<uint8_t> reply_scratch;
  std::vector<PendingReply> pending_replies;
  std::map<uint64_t,Waiter> waiters_;
  void capture(std::vector<uint8_t>& ring, bool present=false) {
    RgfxMsgHeader h{};
    std::memcpy(&h,ring.data(),8);
    volatile uint8_t* rec = ring.data();
"""
CAPTURE_END = r"""
    // These are current main's stack-only COMPLETE and notice branches. A full
    // plain COMPLETE joins owned replies only after present_answered declined it.
    if (h.type == RGFX_MSG_PAD || h.size < sizeof h || h.type == kPresentCopied) return;
    if (h.type == RGFX_EVT_COMPLETE && present) return;
    if (plain) {
      bytes.resize(sizeof complete);
      std::memcpy(bytes.data(),&complete,sizeof complete);
    }
    pending_replies.push_back({h.seqno,h.type,std::move(bytes)});
  }
  void enroll(uint64_t seqno, std::vector<uint8_t>* reply, uint32_t reply_type = 4) {
    uint32_t type = 10, seed_order = 0;
    bool is_seed = false;
"""
DONATE_END = r"""
  }
  void flush() {
    for (auto& msg : pending_replies) {
      auto it = waiters_.find(msg.seqno);
      if (it != waiters_.end()) it->second.reply.swap(msg.bytes);
      // Otherwise model a seed/deferred consumer or cancelled/mismatched waiter:
      // its owned snapshot has been used before reclamation, without donation.
    }
"""
RECYCLE_END = r"""
    pending_replies.clear();
    assert(reply_scratch.capacity() <= kLifecycleReplyMax);
  }
  static void finish(std::vector<uint8_t>& reply, size_t maximum) {
    struct { size_t struct_out_max; } rq{maximum};
"""
TESTS = r"""
  }
};
static std::vector<uint8_t> packet(size_t n, uint64_t seq, uint32_t kind=4) {
  std::vector<uint8_t> bytes(n,static_cast<uint8_t>(seq));
  RgfxMsgHeader h{kind,static_cast<uint32_t>(n),seq};
  std::memcpy(bytes.data(),&h,std::min(n,sizeof h));
  return bytes;
}
int main() {
  Host h;
  h.pending_replies.reserve(64); // payload counter excludes batch descriptors/map nodes
  std::vector<uint8_t> output;
  auto dispatch = [&](uint64_t seq) {
    auto ring = packet(32,seq);
    const auto expected = ring;
    output.clear();
    h.enroll(seq,&output);
    counting = true; h.capture(ring); counting = false;
    std::fill(ring.begin(),ring.end(),0x77); // producer owns the returned slot
    h.flush();
    output = std::move(h.waiters_.at(seq).reply);
    h.waiters_.erase(seq);
    counting = true; Host::finish(output,128); counting = false;
    assert(output == expected && "the prior reply must remain owned after ring reuse");
  };
  allocations=0;
  for (uint64_t seq=1;seq<=15;++seq) dispatch(seq);
  const unsigned cold=allocations;
  allocations=0;
  for (uint64_t seq=16;seq<=30;++seq) dispatch(seq);
  const unsigned warm=allocations;
  assert(cold==2 && warm==0 && "the two short buffers must rotate across dispatches");

  // Compare the old per-record snapshot + output copy over the same sequence.
  std::vector<uint8_t> old_output;
  allocations=0;
  for (uint64_t seq=1;seq<=15;++seq) {
    auto ring=packet(32,seq);
    counting=true;
    std::vector<uint8_t> bytes(ring.begin(),ring.end());
    old_output.assign(bytes.begin(),bytes.end());
    counting=false;
  }
  assert(allocations==16);
  std::printf("15 short replies: old payload allocations=%u, rotating cold=%u, warm=%u\n",allocations,cold,warm);

  std::mt19937 random(64);
  for (unsigned round=0;round<100;++round) {
    Host batch;
    std::vector<std::vector<uint8_t>> expected;
    for (unsigned i=0;i<64;++i) {
      const uint64_t seq=1000+i;
      auto ring=packet(16+8*(random()%64),seq,i%5==0 ? RGFX_EVT_COMPLETE : 4);
      // COMPLETE of unusual size remains a full owned reply.
      expected.push_back(ring);
      std::vector<uint8_t> empty;
      if (i%4!=0) batch.enroll(seq,&empty); // some answers have no waiter
      batch.capture(ring);
      std::fill(ring.begin(),ring.end(),0x99);
    }
    assert(batch.pending_replies.size()==64);
    for(unsigned i=0;i<64;++i) assert(batch.pending_replies[i].bytes==expected[i]);
    batch.flush();
    for(auto& [seq,waiter]:batch.waiters_) {
      const auto& original=expected[seq-1000];
      assert(waiter.reply==original); // full answer before status/cache use
      const size_t maximum=random()%180;
      Host::finish(waiter.reply,maximum);
      const size_t n=std::min({original.size(),maximum,kLifecycleReplyMax});
      assert(waiter.reply.size()==n && waiter.reply.capacity()<=kLifecycleReplyMax);
      assert(std::equal(waiter.reply.begin(),waiter.reply.end(),original.begin()));
    }
  }
  for(uint32_t kind:{RGFX_MSG_PAD,kPresentCopied}) for(size_t n:{size_t{8},size_t{16},size_t{128}}) {
    Host skipped;
    auto ring=packet(n,42,kind);
    skipped.capture(ring);
    assert(skipped.pending_replies.empty() && skipped.reply_scratch.empty());
  }
  Host present;
  auto oversized=packet(1024,99,RGFX_EVT_COMPLETE);
  present.capture(oversized,true); // consumed by present_answered, never batched
  assert(present.pending_replies.empty() && present.reply_scratch.capacity()>kLifecycleReplyMax);
  present.flush();
  assert(present.reply_scratch.capacity()<=kLifecycleReplyMax);
  Host refused;
  std::vector<uint8_t> nonempty(32,0x55),large;
  large.reserve(1024);
  refused.enroll(1,&nonempty);
  refused.enroll(2,&large);
  assert(nonempty.size()==32 && nonempty[0]==0x55 && large.capacity()>=1024);
  assert(refused.waiters_.at(1).reply.capacity()==0 && refused.waiters_.at(2).reply.capacity()==0);
  // Removing a donated waiter leaves no pointer into the caller's vector.
  nonempty.clear();
  refused.enroll(3,&nonempty);
  refused.waiters_.erase(3);
  auto late=packet(32,3);
  refused.capture(late); refused.flush();
}
"""


class ControlReplyStorage(unittest.TestCase):
    def run_fixture(self, source, negative=False, assertion=None):
        code = program(source)
        with tempfile.TemporaryDirectory() as temporary:
            binary = str(Path(temporary) / 'control-storage')
            flags = ['-fsanitize=address,undefined', '-fno-omit-frame-pointer'] if os.environ.get('CONTROL_REPLY_SANITIZERS') else []
            subprocess.run([os.environ.get('CXX', 'c++'), '-x', 'c++', '-std=c++17',
                            '-O1', '-g', '-UNDEBUG', '-Wall', '-Wextra', '-Werror',
                            *flags, '-', '-o', binary], input=code, text=True, check=True, timeout=90)
            result = subprocess.run([binary], text=True, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, timeout=30)
            if negative:
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn(assertion or 'the two short buffers must rotate', result.stdout)
            else:
                self.assertEqual(result.returncode, 0, result.stdout)
                print(result.stdout.strip())

    def test_batch_payloads_limits_and_reuse(self):
        self.run_fixture(SOURCE)

    def test_oversized_present_scratch_is_released(self):
        needle = '          std::vector<uint8_t>().swap(reply_scratch);'
        self.assertEqual(SOURCE.count(needle), 1)
        self.run_fixture(SOURCE.replace(needle, '          (void)reply_scratch;', 1),
                         negative=True, assertion='reply_scratch.capacity() <= kLifecycleReplyMax')

    def test_missing_reclamation_loses_steady_state_reuse(self):
        old = '                reply_scratch.swap(msg.bytes);'
        self.assertEqual(SOURCE.count(old), 1)
        self.run_fixture(SOURCE.replace(old, '                (void)msg;', 1), negative=True)


if __name__ == '__main__':
    unittest.main()
