cmake_minimum_required(VERSION 3.22.1)
project(svp_audio)

# Build libopus from source.
# Requires: git submodule add https://gitlab.xiph.org/xiph/opus.git \
#           android/app/src/main/cpp/opus
add_subdirectory(opus)

add_library(svp_audio SHARED opus_jni.cpp)

target_include_directories(svp_audio PRIVATE opus/include)

target_link_libraries(svp_audio
        opus
        android
        log)
