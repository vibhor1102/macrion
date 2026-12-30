#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../../.." && pwd)"
INC_TEMPLATE="$ROOT_DIR/core/smart/detection/src/main/cpp/detector/matching/template"
TEST_DIR="$ROOT_DIR/core/smart/detection/src/test/cpp"
OUT_DIR="${TMPDIR:-/tmp}/macrion-hsv-host-tests"
mkdir -p "$OUT_DIR"

echo "==> Compiling adaptive_hsv_verifier_tests (AVX2 -march=native)"
g++ -O3 -march=native -std=c++17 -Wall -Wextra -I"$INC_TEMPLATE" \
    "$TEST_DIR/adaptive_hsv_verifier_tests.cpp" -o "$OUT_DIR/adaptive_hsv_tests_avx2"
"$OUT_DIR/adaptive_hsv_tests_avx2"

echo "==> Compiling adaptive_hsv_verifier_tests (portable scalar)"
g++ -O3 -std=c++17 -Wall -Wextra -I"$INC_TEMPLATE" \
    "$TEST_DIR/adaptive_hsv_verifier_tests.cpp" -o "$OUT_DIR/adaptive_hsv_tests_scalar"
"$OUT_DIR/adaptive_hsv_tests_scalar"

echo "==> Compiling hsv_window_search_tests"
g++ -O3 -std=c++17 -I"$INC_TEMPLATE" \
    "$TEST_DIR/hsv_window_search_tests.cpp" -o "$OUT_DIR/hsv_window_search_tests"
"$OUT_DIR/hsv_window_search_tests"

echo "All native HSV host tests passed."
