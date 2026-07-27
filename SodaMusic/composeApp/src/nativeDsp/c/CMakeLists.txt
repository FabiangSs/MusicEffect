# SodaDSP native engine - built for Android via the NDK toolchain that Gradle
# selects through externalNativeBuild. Produces libsodadsp.so, loaded from
# Kotlin as System.loadLibrary("sodadsp").
cmake_minimum_required(VERSION 3.18.1)
project(sodadsp C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)

# -O2 keeps the DSP chain comfortably real-time on a phone; -ffast-math is
# intentionally avoided so tanhf()/sqrtf() edge behaviour stays well-defined.
add_compile_options(-O2 -Wall -Wno-unused-parameter -fvisibility=hidden)

add_library(sodadsp SHARED
    soda_dsp.c
    soda_jni.c)

# jnigraphics/log aren't needed; just link the bare minimum.
find_library(log-lib log)

target_link_libraries(sodadsp
    ${log-lib}
    m)
