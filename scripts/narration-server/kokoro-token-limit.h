// Backport the token bound from sherpa-onnx #4396 while retaining the 1.12.21
// lexicon and espeak-ng frontend. Kokoro selects a style row by *inner* length,
// so a table with 510 rows accepts at most 509 IDs between the two PADs.
#pragma once

#include <cstddef>
#include <cstdint>
#include <utility>
#include <vector>

namespace sherpa_onnx {
inline void AppendKokoroChunks(std::vector<int64_t> ids, size_t limit,
                               std::vector<std::vector<int64_t>> &out) {
  if (ids.size() <= limit + 2) {
    out.push_back(std::move(ids));
    return;
  }

  const size_t end = ids.size() - 1;
  for (size_t start = 1; start < end;) {
    const size_t remaining = end - start;
    size_t stop = end;
    if (remaining > limit) {
      // Balance the pieces to avoid a tiny last clip. Both bundled Kokoro
      // vocabularies use 16 for space. Fall back to a hard cut for long words.
      const size_t pieces = (remaining + limit - 1) / limit;
      stop = start + (remaining + pieces - 1) / pieces;
      for (size_t i = stop; i > start + (stop - start) / 2; --i) {
        if (ids[i - 1] == 16) {
          stop = i;
          break;
        }
      }
    }
    out.emplace_back();
    auto &part = out.back();
    part.reserve(stop - start + 2);
    part.push_back(0);
    part.insert(part.end(), ids.begin() + start, ids.begin() + stop);
    part.push_back(0);
    start = stop;
  }
}
}  // namespace sherpa_onnx
