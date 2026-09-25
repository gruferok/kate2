#!/bin/bash
GO_BIN="C:/Program Files/Go/bin/go.exe"
NDK_TOOLCHAIN="C:/Users/Miia/AppData/Local/Android/Sdk/ndk/30.0.14904198/toolchains/llvm/prebuilt/windows-x86_64/bin"
SOURCE="C:/kate2/native/vk_tls_spoof/main.go"
MOD_DIR="C:/kate2/native/vk_tls_spoof"

cd "$MOD_DIR"

exec > build_all.log 2>&1

echo "Building ARM64..."
export CC="$NDK_TOOLCHAIN/aarch64-linux-android24-clang"
export GOOS=android
export GOARCH=arm64
# ... previous lines ...
export CGO_ENABLED=1
export CGO_CFLAGS="-I C:/Users/Miia/AppData/Local/Android/Sdk/ndk/30.0.14904198/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/include"
"$GO_BIN" build -buildmode=c-shared -o "C:/kate2/app/src/main/jniLibs/arm64-v8a/libvk_tls_spoof.so" "$SOURCE"


echo "Building ARMv7..."
export CC="$NDK_TOOLCHAIN/armv7a-linux-androideabi24-clang"
export GOOS=android
export GOARCH=arm
export CGO_ENABLED=1
"$GO_BIN" build -buildmode=c-shared -o "C:/kate2/app/src/main/jniLibs/armeabi-v7a/libvk_tls_spoof.so" "$SOURCE"

echo "Building x86_64..."
export CC="$NDK_TOOLCHAIN/x86_64-linux-android24-clang"
export GOOS=android
export GOARCH=amd64
export CGO_ENABLED=1
"$GO_BIN" build -buildmode=c-shared -o "C:/kate2/app/src/main/jniLibs/x86_64/libvk_tls_spoof.so" "$SOURCE"
