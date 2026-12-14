cmake_minimum_required(VERSION 3.22.1)
project("dragonfly_core" C)

add_library(dragonfly_core SHARED
    dragonfly_core.c
)

target_compile_options(dragonfly_core PRIVATE
    -O3
    -ffast-math
    -fno-math-errno
    -fomit-frame-pointer
    -std=c11
    -Wall
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    # Samsung Exynos 1280 (s5e8825): 2x Cortex-A78 + 6x Cortex-A55, ARMv8.2-A + NEON/FP16
    target_compile_options(dragonfly_core PRIVATE -march=armv8.2-a -mtune=cortex-a78)
endif()

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)
target_link_libraries(dragonfly_core m ${log-lib} ${jnigraphics-lib})
