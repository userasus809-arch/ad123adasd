// SPDX-License-Identifier: GPL-3.0-or-later
// Test the real loader with synthetic words; no firmware or executable payload.
#include <cassert>
#include <cstdlib>
#include "../../kernel/loader.cpp"

static std::vector<std::pair<uint64_t, size_t>> writes;
bool idroid::vm::write_code(uint64_t addr, const void* bytes, size_t n, bool kept) {
  assert(!kept);
  writes.emplace_back(addr, n);
  memcpy(reinterpret_cast<void*>(addr), bytes, n);
  return true;
}
void idroid::fatal(const char*, ...) { std::abort(); }

static void check_cache_writes() {
  constexpr size_t page = idroid::vm::kPage;
  alignas(page) static uint8_t data[2 * page];
  static uint8_t expected[sizeof data];
  memset(data, 0x5a, sizeof data);
  memcpy(expected, data, sizeof data);
  const auto base = reinterpret_cast<uint64_t>(data);
  std::vector<std::pair<uint64_t, uint32_t>> patches{
      {base + page, 3}, {base + page - 4, 2}, {base + page - 16, 1}};
  for (auto [addr, word] : patches) memcpy(expected + (addr - base), &word, sizeof word);
  idroid::loader::patch_pages_words(patches);
  assert(!memcmp(data, expected, sizeof data));
  assert(writes.size() == 2);
  assert(writes[0].first == base + page - 16 && writes[0].second == 16);
  assert(writes[1].first == base + page && writes[1].second == 4);
}

int main() {
  check_cache_writes();
  printf("loaderwordstest: page-local spans and full bytes match\n");
}
