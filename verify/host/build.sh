#!/bin/sh
# Builds libnativegauss.so for this machine, so that the unit tests run the real native code:
#   verify/host/build.sh && ./gradlew :liquidglass:testDebugUnitTest -PhostNative=verify/build
set -eu
cd "$(dirname "$0")/../.."
java_home=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
cpp=liquidglass/src/main/cpp
mkdir -p verify/build
${CXX:-c++} -std=c++17 -O3 -ffast-math -fPIC -shared -Wall -Wextra -Iverify/host -I"$cpp" \
    -I"$java_home/include" -I"$java_home/include/linux" -I"$java_home/include/darwin" \
    "$cpp/glass.cpp" "$cpp/native-lib.cpp" verify/host/bitmap.cpp -o verify/build/libnativegauss.so
