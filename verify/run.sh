#!/bin/sh
# Everything about the library that can be checked without a device, in one or two minutes. What each part
# says about the library: verify/INVARIANTS.md. Parts whose tools are missing are named and left out:
#   c++; python3, with `pip install z3-solver` for the lemmas; aarch64-linux-gnu-g++ and qemu-aarch64 for
#   the ARM kernels; an Android SDK (local.properties or ANDROID_HOME) for the tests that draw.
set -u
cd "$(dirname "$0")/.."
out=verify/build
cpp=liquidglass/src/main/cpp
cxx=${CXX:-c++}
mkdir -p "$out"
rm -f "$out"/*.log "$out"/*.failed

part() {  # name, command...: in the background, all at once
    name=$1; shift
    { "$@" >"$out/$name.log" 2>&1 || touch "$out/$name.failed"; } &
}
kernels() {  # compiler, name, runner, cases, flags...
    compiler=$1 name=$2 runner=$3 cases=$4; shift 4
    "$compiler" -std=c++17 -Wall -Wextra -I"$cpp" "$@" -c "$cpp/glass.cpp" -o "$out/$name.o" &&
        "$compiler" -std=c++17 -I"$cpp" $(echo "$@" | sed 's/-O3 -ffast-math/-O2/') verify/native/kernel_properties.cpp "$out/$name.o" -o "$out/$name" &&
        $runner "$out/$name" "$cases"
}
cpp_proof() {  # name, flags...
    name=$1; shift
    "$cxx" -std=c++17 -O3 "$@" -pthread "verify/proofs/$name.cpp" -o "$out/$name" && "$out/$name"
}
drawing() {
    verify/host/build.sh && ./gradlew --console=plain :liquidglass:testDebugUnitTest :app:testDebugUnitTest -PhostNative=verify/build
}

part config python3 verify/config.py
part view_tree python3 verify/proofs/view_tree.py
if python3 -c 'import z3' 2>/dev/null; then part lemmas python3 verify/proofs/lemmas.py; else echo "left out: lemmas (no z3)"; fi
part exhaustive cpp_proof exhaustive -ffast-math
part paths cpp_proof paths
part kernels kernels "$cxx" kernels_host "" 400 -O3 -ffast-math
part kernels_sanitized kernels "$cxx" kernels_san "" 100 -O1 -g -fsanitize=address,undefined -fno-sanitize-recover=undefined
if command -v aarch64-linux-gnu-g++ >/dev/null && command -v qemu-aarch64 >/dev/null; then
    part kernels_arm64 kernels aarch64-linux-gnu-g++ kernels_arm qemu-aarch64 60 -O3 -ffast-math -static
else
    echo "left out: kernels_arm64 (no cross compiler or qemu)"
fi
wait
if [ -f local.properties ] || [ -n "${ANDROID_HOME:-}" ]; then part drawing drawing; wait; else echo "left out: drawing (no Android SDK)"; fi

status=0
for log in "$out"/*.log; do
    name=$(basename "$log" .log)
    if [ -e "$out/$name.failed" ]; then status=1; echo "FAILED  $name"; tail -n 25 "$log"; else echo "ok      $name"; fi
done
exit $status
