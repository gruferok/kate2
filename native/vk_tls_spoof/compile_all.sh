#!/usr/bin/env bash
# Build libvk_tls_spoof.so for every ABI the app ships (arm64-v8a, armeabi-v7a, x86_64).
#
# The previous version of this script hard-coded one Windows machine
# (C:/kate2, C:/Program Files/Go, C:/Users/Miia/AppData/...) and could not run anywhere
# else — including CI. Everything is now taken from the environment:
#
#   ANDROID_NDK_HOME   NDK root (default: $ANDROID_HOME/ndk/$NDK_VERSION)
#   NDK_VERSION        default 30.0.14904198 (must match app/build.gradle.kts)
#   ANDROID_API        default 24 (app minSdk)
#   OUT_DIR            default <repo>/app/src/main/jniLibs
#   GO                 default `go` from PATH
#
# Requirements: Go >= 1.21 with cgo, and the NDK toolchain for the target ABIs.
# Usage: native/vk_tls_spoof/compile_all.sh [abi ...]
set -euo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)

NDK_VERSION=${NDK_VERSION:-30.0.14904198}
ANDROID_API=${ANDROID_API:-24}
OUT_DIR=${OUT_DIR:-$REPO/app/src/main/jniLibs}
GO=${GO:-go}

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    for base in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
        [[ -n "$base" && -d "$base/ndk/$NDK_VERSION" ]] && ANDROID_NDK_HOME="$base/ndk/$NDK_VERSION" && break
    done
fi
if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "error: NDK $NDK_VERSION not found. Set ANDROID_NDK_HOME." >&2
    echo "       (sdkmanager --install \"ndk;$NDK_VERSION\")" >&2
    exit 1
fi

HOST_TAG=linux-x86_64
case "$(uname -s)" in
    Darwin) HOST_TAG=darwin-x86_64 ;;
    MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64 ;;
esac
TOOLCHAIN=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin
[[ -d "$TOOLCHAIN" ]] || { echo "error: no toolchain at $TOOLCHAIN" >&2; exit 1; }

# abi -> (GOARCH, clang prefix)
abi_goarch() { case "$1" in arm64-v8a) echo arm64 ;; armeabi-v7a) echo arm ;; x86_64) echo amd64 ;; *) return 1 ;; esac; }
abi_cc() {
    case "$1" in
        arm64-v8a)   echo "$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang" ;;
        armeabi-v7a) echo "$TOOLCHAIN/armv7a-linux-androideabi${ANDROID_API}-clang" ;;
        x86_64)      echo "$TOOLCHAIN/x86_64-linux-android${ANDROID_API}-clang" ;;
        *) return 1 ;;
    esac
}

ABIS=("$@")
[[ ${#ABIS[@]} -eq 0 ]] && ABIS=(arm64-v8a armeabi-v7a x86_64)

cd "$HERE"
export GO111MODULE=on
export CGO_ENABLED=1
export GOOS=android

# The module cache must be populated before building: proxy.golang.org is not reachable
# from every build host, so a vendored download step (`go mod download`) is expected to
# have run already (CI does it).
for abi in "${ABIS[@]}"; do
    goarch=$(abi_goarch "$abi") || { echo "error: unknown ABI $abi" >&2; exit 2; }
    cc=$(abi_cc "$abi") || { echo "error: unknown ABI $abi" >&2; exit 2; }
    [[ -x "$cc" ]] || { echo "error: missing compiler $cc" >&2; exit 1; }

    out="$OUT_DIR/$abi/libvk_tls_spoof.so"
    mkdir -p "$(dirname "$out")"
    echo "==> $abi (GOARCH=$goarch, api=$ANDROID_API)"
    GOARCH=$goarch CC=$cc "$GO" build -trimpath -buildmode=c-shared -o "$out" .
    echo "    $(du -h "$out" | cut -f1)  $out"
done

echo "done."
