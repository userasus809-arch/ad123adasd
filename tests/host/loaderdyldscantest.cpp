// SPDX-License-Identifier: GPL-3.0-or-later
// Keep instruction substitution, SVC pairing and vector-boundary behavior together.
#include <sys/syscall.h>
#include <cassert>
#include <cstdlib>
#include "../../kernel/loader.cpp"
uint32_t idroid::g_log_mask;
void idroid::logf(const char*, ...) {}
void idroid::fatal(const char*, ...) { std::abort(); }
static void check_dyld_scan() {
  using namespace idroid::loader;
  const size_t page = sysconf(_SC_PAGESIZE), len = 2 * page;
  int fd = static_cast<int>(syscall(SYS_memfd_create, "dyld-scan", 1));
  if (fd < 0 || ftruncate(fd, len + page)) std::abort();
  auto* w = static_cast<uint32_t*>(mmap(nullptr, len + page, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0));
  close(fd);
  if (w == MAP_FAILED || mprotect(w + len / 4, page, PROT_NONE)) std::abort();
  const auto addr = reinterpret_cast<uint64_t>(w);
  constexpr uint32_t words[] = {
      kSvcInsn, 0xd65f03c0, kSvcInsn, 0xd65f0fff, kSvcInsn, 0xd65f0bff,
      kSvcInsn, 0x54000003, kSvcInsn, 0x54000002, kSvcInsn, 0xd53bd063,
      kSvcInsn, 0xd53bd042, kSvcInsn, kSvcInsn, 0xd65f03c0, kSvcInsn};
  for (size_t i = 0; i < len / 4; ++i) w[i] = words[i % (sizeof words / 4)];
  w[page / 4 - 1] = kSvcInsn;
  w[page / 4] = 0xd65f03c0;
  w[len / 4 - 1] = kSvcInsn;
  std::vector<uint32_t> expected(w, w + len / 4);
  for (auto& x : expected) {
    if ((x & 0xffffffe0u) == 0xd53bd060u) x = 0xaa1203e0u | (x & 31);
    else if ((x & kMrsTpidrMask) == kMrsTpidrEl0) x = kMovFromXzr | (x & 31);
  }
  std::vector<uint64_t> old, sites;
  for (size_t i = 0; i + 1 < expected.size(); ++i)
    if (expected[i] == kSvcInsn && is_safe_svc_next(expected[i + 1])) old.push_back(addr + i * 4);
  rewrite_text<true>(addr, len, &sites);
  assert(!old.empty() && sites == old && !memcmp(w, expected.data(), len));
  // Keep only complete pairs, including when the last return is truncated.
  // The original 2-page fixture can exceed the one-page trampoline budget.
  uint32_t pair[] = {kSvcInsn, 0xd65f03c0u};
  const auto pair_addr = reinterpret_cast<uint64_t>(pair);
  for (size_t n = 0; n <= sizeof pair; ++n) {
    std::vector<uint64_t> small;
    rewrite_text<true>(pair_addr, n, &small);
    if (n < sizeof pair) assert(small.empty());
    else assert(small.size() == 1 && small[0] == pair_addr);
  }
  // No section metadata can suppress a substitution on either path.
  memcpy(w, words, sizeof words);
  rewrite_tpidrro(addr, sizeof words);
  assert(!memcmp(w, expected.data(), sizeof words));
  printf("dyld scan: %zu file bytes, %zu sites match two passes, guard and short pairs ok\n", len, sites.size());
  munmap(w, len + page);
}

int main() { check_dyld_scan(); }
