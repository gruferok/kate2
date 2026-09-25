#!/bin/bash
GO_BIN="C:/Program Files/Go/bin/go.exe"
NDK_TOOLCHAIN="C:/Users/Miia/AppData/Local/Android/Sdk/ndk/30.0.14904198/toolchains/llvm/prebuilt/windows-x86_64/bin"
SOURCE="C:/kate2/native/vk_tls_spoof/main.go"

echo "Using Go: $GO_BIN"
echo "Using NDK Toolchain: $NDK_TOOLCHAIN"

export CC="$NDK_TOOLCHAIN/aarch64-linux-android24-clang"
export GOOS=android
export GOARCH=arm64
export CGO_ENABLED=1

echo "Starting build..."
"$GO_BIN" build -buildmode=c-shared -o "C:/kate2/app/src/main/jniLibs/arm64-v8a/libvk_tls_spoof.so" "$SOURCE" 2>&1
echo "Build finished with exit code $?"
