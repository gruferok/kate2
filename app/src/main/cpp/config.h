/*
 * Hand-written config.h for building libmp3lame with the Android NDK.
 *
 * LAME normally generates this via autoconf, which we cannot run for a
 * cross-compiled NDK target. Only the probes libmp3lame actually reads are
 * defined here; everything else (mpglib decoder, analyzer hooks, i386 asm)
 * stays off — we encode only, and the asm sources are x86-32 nasm which the
 * NDK cannot assemble.
 */
#ifndef LAME_ANDROID_CONFIG_H
#define LAME_ANDROID_CONFIG_H

#define PACKAGE "lame"
#define VERSION "3.100"

#define STDC_HEADERS 1
#define HAVE_ERRNO_H 1
#define HAVE_FCNTL_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_LIMITS_H 1
#define HAVE_STDINT_H 1
#define HAVE_STDLIB_H 1
#define HAVE_STRING_H 1
#define HAVE_STRINGS_H 1
#define HAVE_SYS_STAT_H 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_UNISTD_H 1
#define HAVE_MEMCPY 1
#define HAVE_MEMSET 1
#define HAVE_STRCHR 1
#define HAVE_LONG_LONG 1

/* bionic has these; util.c uses them for the CPU-time based ETA only. */
#define HAVE_CLOCK_GETTIME 1

/* Float typedefs autoconf would emit. */
#define ieee754_float32_t float
#define ieee754_float64_t double

/* Faster quantization path; safe on any IEEE-754 target (ARM + x86). */
#define TAKEHIRO_IEEE754_HACK 1

#endif /* LAME_ANDROID_CONFIG_H */
