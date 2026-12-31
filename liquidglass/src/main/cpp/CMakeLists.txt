cmake_minimum_required(VERSION 3.18.1)
project(nativegauss CXX)

add_library(nativegauss SHARED native-lib.cpp glass.cpp)

set_target_properties(nativegauss PROPERTIES
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON
    CXX_VISIBILITY_PRESET hidden)

# Optimised in debug builds too: these are per-frame loops, unoptimised they are about ten times slower
target_compile_options(nativegauss PRIVATE
    -O3 -ffast-math -fno-exceptions -fno-rtti -Wall -Wextra)

target_link_libraries(nativegauss jnigraphics m)
