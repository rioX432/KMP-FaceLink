#!/usr/bin/env bash
# Builds facelink-native, stages its binary artifacts (header + static and dynamic library) into
# an out-of-tree directory, compiles c/consumer_smoke.c with the system C compiler against the
# staged copies only, runs both binaries and prints a receipt (toolchain, hashes, results).
#
# Usage: rust/crates/facelink-native/c/run_c_consumer.sh [--bench]
# Exit code: 0 when both consumers pass, non-zero otherwise.
set -euo pipefail

crate_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
workspace_dir="$(cd "${crate_dir}/../.." && pwd)"
stage_dir="${workspace_dir}/target/facelink-native-stage"
cc_bin="${CC:-cc}"

cd "${workspace_dir}"
cargo build --locked --release -p facelink-native
# The linker flags the Rust standard library needs in a static link, as rustc reports them.
native_libs="$(cargo rustc --locked --release -p facelink-native --lib --crate-type staticlib \
    -- --print native-static-libs 2>&1 | sed -n 's/^note: native-static-libs: //p' | tail -n 1)"
if [[ -z "${native_libs}" ]]; then
    echo "could not determine native-static-libs" >&2
    exit 1
fi

case "$(uname -s)" in
    Darwin) dylib="libfacelink_native.dylib" ;;
    *) dylib="libfacelink_native.so" ;;
esac

rm -rf "${stage_dir}"
mkdir -p "${stage_dir}/include" "${stage_dir}/lib" "${stage_dir}/bin"
cp "${crate_dir}/include/facelink_native.h" "${stage_dir}/include/"
cp "target/release/libfacelink_native.a" "target/release/${dylib}" "${stage_dir}/lib/"

cflags=(-std=c11 -Wall -Wextra -Werror -pedantic -O2 -I "${stage_dir}/include")
# shellcheck disable=SC2086 # native_libs is a list of linker flags.
"${cc_bin}" "${cflags[@]}" "${crate_dir}/c/consumer_smoke.c" "${stage_dir}/lib/libfacelink_native.a" \
    ${native_libs} -o "${stage_dir}/bin/consumer_static"
"${cc_bin}" "${cflags[@]}" "${crate_dir}/c/consumer_smoke.c" -L "${stage_dir}/lib" -lfacelink_native \
    -Wl,-rpath,"${stage_dir}/lib" -o "${stage_dir}/bin/consumer_dynamic"

hash_file() {
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi
}

echo "== receipt =="
echo "git: $(git -C "${workspace_dir}" rev-parse HEAD 2>/dev/null || echo unknown)"
echo "rustc: $(rustc --version)"
echo "cc: $("${cc_bin}" --version | head -n 1)"
echo "native-static-libs: ${native_libs}"
hash_file "${stage_dir}/include/facelink_native.h"
hash_file "${crate_dir}/c/consumer_smoke.c"
hash_file "${stage_dir}/lib/libfacelink_native.a"
hash_file "${stage_dir}/lib/${dylib}"
if command -v ldd >/dev/null 2>&1; then
    ldd "${stage_dir}/bin/consumer_dynamic" | grep facelink_native
fi

echo "== static consumer =="
"${stage_dir}/bin/consumer_static" "$@"
echo "== dynamic consumer =="
"${stage_dir}/bin/consumer_dynamic" "$@"
