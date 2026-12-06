cmake_minimum_required(VERSION 3.22.1)
project("collector_native" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(collector_native SHARED
    native_bridge.cpp
    yuv_ops.cpp
    watermark_detector.cpp
    temporal_inpaint.cpp
)

target_compile_options(collector_native PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(collector_native
    ${log-lib}
    ${jnigraphics-lib}
)
