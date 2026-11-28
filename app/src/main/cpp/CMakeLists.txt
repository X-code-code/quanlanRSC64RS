cmake_minimum_required(VERSION 3.22.1)
project(pointguide_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ncnn_DIR ${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}/lib/cmake/ncnn)
find_package(ncnn REQUIRED)

add_library(pointguide_native SHARED native_engine.cpp)

target_link_libraries(
    pointguide_native
    PRIVATE
    ncnn
    android
    jnigraphics
    log
)
