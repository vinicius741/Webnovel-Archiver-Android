#include "kokoro-token-limit.h"

#include <cassert>

int main() {
  // Check the largest legal length, both crash lengths, and multi-part
  // sequences with and without spaces. No dropped or duplicated token IDs.
  for (size_t count : {1, 508, 509, 510, 511, 1018, 5000}) {
    for (bool spaces : {false, true}) {
      std::vector<int64_t> input{0};
      for (size_t i = 0; i < count; ++i) {
        input.push_back(spaces && i % 9 == 0 ? 16 : 20 + i % 100);
      }
      input.push_back(0);
      std::vector<std::vector<int64_t>> parts;
      sherpa_onnx::AppendKokoroChunks(input, 509, parts);
      assert((parts.size() == 1) == (count <= 509));
      std::vector<int64_t> joined{0};
      for (const auto &part : parts) {
        assert(part.size() > 2 && part.size() <= 511);
        assert(part.front() == 0 && part.back() == 0);
        joined.insert(joined.end(), part.begin() + 1, part.end() - 1);
      }
      joined.push_back(0);
      assert(joined == input);
    }
  }
}
