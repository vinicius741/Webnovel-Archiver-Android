#!/usr/bin/env bash
# Called by setup.sh with an isolated Python environment containing CMake and Ninja.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
VERSION="$1"
DEST="$2"
WORK="$3"
cd "$WORK"
c++ -std=c++17 "$HERE/kokoro-token-limit-test.cc" -o test-limit
./test-limit
curl -fsSL --retry 3 -o sherpa.tar.gz "https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/refs/tags/v$VERSION"
python - <<'PY'
import hashlib
from pathlib import Path
if hashlib.sha256(Path("sherpa.tar.gz").read_bytes()).hexdigest() != "cd5095adc7ec03e04835c828c050b82960dbca13dd3e29b6ca08e12dccea6efc":
    raise SystemExit("Unexpected sherpa-onnx source archive")
PY
tar -xzf sherpa.tar.gz
SRC="$WORK/sherpa-onnx-$VERSION"
cp "$HERE/kokoro-token-limit.h" "$SRC/sherpa-onnx/csrc/"
# Fail closed on a changed frontend. Mark the library so a stale install cannot
# silently run the unguarded model. Keep temporary paths out of the runtime search path.
python - "$SRC" <<'PY'
import sys
from pathlib import Path
root = Path(sys.argv[1])
def replace(path, old, new):
    text = path.read_text()
    if text.count(old) != 1:
        raise SystemExit(f"Unexpected sherpa-onnx source in {path}")
    path.write_text(text.replace(old, new))

src = root / "sherpa-onnx/csrc"
impl = src / "offline-tts-kokoro-impl.h"
replace(impl, "#include <iomanip>", '#include <iomanip>\n#include "sherpa-onnx/csrc/kokoro-token-limit.h"')
replace(impl, "x.push_back(std::move(i.tokens));",
        "AppendKokoroChunks(std::move(i.tokens), meta_data.max_token_len - 1, x);")
replace(src / "version.cc", '"1.12.21"', '"1.12.21-wna1"')
replace(root / "CMakeLists.txt", "set(CMAKE_INSTALL_RPATH_USE_LINK_PATH TRUE)",
        "set(CMAKE_INSTALL_RPATH_USE_LINK_PATH FALSE)")
PY
cmake -S "$SRC" -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DCMAKE_BUILD_WITH_INSTALL_RPATH=ON -DCMAKE_CXX_FLAGS="-include cstdint" \
  -DSHERPA_ONNX_ENABLE_BINARY=OFF -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF \
  -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
  -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF -DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=OFF
cmake --build build --target sherpa-onnx-c-api --parallel 4
copied=" "
for file in build/_deps/onnxruntime-src/lib/libonnxruntime.* build/lib/libsherpa-onnx-c-api.*; do
  name="$(basename "$file")"
  cp -P "$file" "$DEST/$name.new"
  mv -f "$DEST/$name.new" "$DEST/$name"
  copied="$copied$name "
done
# Remove versioned libraries an earlier install left under other names.
for file in "$DEST"/libonnxruntime.* "$DEST"/libsherpa-onnx-c-api.*; do
  case "$copied" in
    *" $(basename "$file") "*) ;;
    *) rm -f "$file" ;;
  esac
done
