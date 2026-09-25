cmake_minimum_required(VERSION 3.22.1)
project(emo_mp3 C)

# libmp3lame (3.100), encoder-only build.
#   - mpglib_interface.c is excluded (that is the DECODER; we never decode with
#     LAME, MediaCodec does that) so HAVE_MPGLIB stays undefined.
#   - i386/*.nas and vector/*.c are x86-specific hand-written asm/intrinsics
#     that the NDK toolchain cannot build for arm64 — the portable C paths in
#     fft.c / quantize.c are used instead.
file(GLOB LAME_SOURCES ${CMAKE_CURRENT_SOURCE_DIR}/lame/*.c)

add_library(mp3lame STATIC ${LAME_SOURCES})
target_include_directories(mp3lame PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_compile_definitions(mp3lame PRIVATE HAVE_CONFIG_H)
# LAME 3.100 is old C: it trips a pile of modern -W defaults that would drown
# out our own warnings. Silence only those, keep -O2 for encode throughput.
target_compile_options(mp3lame PRIVATE
        -O2 -ffast-math -fomit-frame-pointer
        -Wno-implicit-function-declaration
        -Wno-shift-negative-value
        -Wno-pointer-sign
        -Wno-deprecated-non-prototype)

add_library(emo_mp3 SHARED lame_jni.c)
target_include_directories(emo_mp3 PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_link_libraries(emo_mp3 mp3lame log)
