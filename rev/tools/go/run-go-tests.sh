#!/usr/bin/env bash
# Compile, vet and test native/vk_tls_spoof — and build the JNI library — without
# Android SDK/NDK and without proxy.golang.org.
#
# What this proves locally:
#   * the Go source compiles and passes go vet (it did NOT before V16: five API errors,
#     see rev/report/1_V16.md);
#   * the uTLS request path actually works: the tests run a real TLS handshake against
#     httptest and assert the ClientHello carries Chrome's GREASE values;
#   * `-buildmode=c-shared` links and exports Java_..._ExecuteRequest — for the HOST
#     architecture. The Android .so need the NDK (dl.google.com is blocked here); CI
#     builds those three ABIs with the same compile_all.sh (see .github/workflows/ci.yml).
#
# Requirements
#   Go          pip3 install --target $HOME/.cache/tc/go go-bin==1.27.3
#               (or any Go >= 1.21 on PATH as `go`)
#   jni.h       taken from OpenJDK via api.github.com, because jdk4py ships a JRE
#               and a JRE has no headers. Cached in $WORK/jni.
#
# Usage: rev/tools/go/run-go-tests.sh
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
MODULE="$ROOT/native/vk_tls_spoof"
TOOLS="$ROOT/rev/tools/go"
WORK="${GO_HARNESS_WORK:-/tmp/go-harness}"
LOG="$ROOT/rev/report/go-tests.log"

export GOROOT="${GOROOT:-$HOME/.cache/tc/go/go}"
export PATH="$GOROOT/bin:$PATH"
export GOCACHE="${GOCACHE:-$HOME/.cache/tc/gocache}"
export GOPATH="${GOPATH:-$HOME/.cache/tc/gopath}"
export GOTOOLCHAIN=local
export GOPROXY="${GOPROXY:-off}"
export GOFLAGS=-mod=mod

mkdir -p "$WORK" "$(dirname "$LOG")"
: >"$LOG"
cd "$ROOT" || exit 1

{
    echo "Go harness — $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "go     : $(go version 2>&1)"
    echo "module : $(git rev-parse --short HEAD 2>/dev/null || echo 'no git')"
    echo
} | tee -a "$LOG"

echo "== 1/5 jni.h" | tee -a "$LOG"
if [[ ! -f "$WORK/jni/include/jni.h" ]]; then
    python3 - "$WORK" <<'PY' 2>&1 | tee -a "$LOG"
import base64, json, pathlib, sys, urllib.request
work = pathlib.Path(sys.argv[1]) / "jni" / "include"
work.mkdir(parents=True, exist_ok=True)
for path, name in [("src/java.base/share/native/include/jni.h", "jni.h"),
                   ("src/java.base/unix/native/include/jni_md.h", "jni_md.h")]:
    url = f"https://api.github.com/repos/openjdk/jdk/contents/{path}?ref=jdk-21-ga"
    data = json.load(urllib.request.urlopen(url, timeout=60))
    (work / name).write_bytes(base64.b64decode(data["content"]))
    print(f"  {name}: {data['size']} bytes")
PY
else
    echo "  cached: $WORK/jni/include/jni.h" | tee -a "$LOG"
fi
JNI="$WORK/jni/include"

echo | tee -a "$LOG"
echo "== 2/5 module sources (github tags, verified against go.sum)" | tee -a "$LOG"
if ! python3 "$TOOLS/fetch-modules.py" "$MODULE" "$WORK" 2>&1 | tee -a "$LOG"; then
    echo "module verification failed — see $LOG" >&2
    exit 1
fi

# Build in a scratch copy: go.mod gets `replace` lines that must never be committed.
BUILD="$WORK/build"
rm -rf "$BUILD"; cp -a "$MODULE" "$BUILD"
{
    echo
    for mod in github.com/refraction-networking/utls github.com/andybalholm/brotli \
               github.com/klauspost/compress golang.org/x/crypto golang.org/x/sys; do
        echo "replace $mod => $WORK/tree/$mod"
    done
} >> "$BUILD/go.mod"
cd "$BUILD" || exit 1

echo | tee -a "$LOG"
echo "== 3/5 go vet + gofmt" | tee -a "$LOG"
VET=0
{
    echo "--- go vet"
    CGO_ENABLED=1 CGO_CFLAGS="-I$JNI" go vet ./... 2>&1 && echo "vet: ok"
} | tee -a "$LOG" || VET=1
FMT=$(gofmt -l . | tee -a "$LOG")
[[ -z "$FMT" ]] && echo "gofmt: ok" | tee -a "$LOG" || { echo "gofmt: FILES NEED FORMATTING" | tee -a "$LOG"; VET=1; }

echo | tee -a "$LOG"
echo "== 4/5 go test" | tee -a "$LOG"
TESTS=0
CGO_ENABLED=1 CGO_CFLAGS="-I$JNI" go test -v ./... 2>&1 | tee -a "$LOG" || TESTS=1

echo | tee -a "$LOG"
echo "== 5/5 c-shared build (host arch) + symbol check" | tee -a "$LOG"
SHARED=0
if CGO_ENABLED=1 CGO_CFLAGS="-I$JNI" go build -buildmode=c-shared -o libvk_tls_spoof_host.so . 2>&1 | tee -a "$LOG"; then
    if nm -D --defined-only libvk_tls_spoof_host.so | grep -q "Java_com_katplus_app_data_remote_NativeVkClient_ExecuteRequest"; then
        echo "  JNI export present, $(du -h libvk_tls_spoof_host.so | cut -f1)" | tee -a "$LOG"
    else
        echo "  JNI EXPORT MISSING" | tee -a "$LOG"; SHARED=1
    fi
    go version -m libvk_tls_spoof_host.so | head -3 | tee -a "$LOG"
else
    SHARED=1
fi

echo | tee -a "$LOG"
echo "== summary" | tee -a "$LOG"
echo "  vet+fmt    : $([[ $VET -eq 0 ]] && echo PASS || echo FAIL)" | tee -a "$LOG"
echo "  go test    : $([[ $TESTS -eq 0 ]] && echo PASS || echo FAIL)" | tee -a "$LOG"
echo "  c-shared   : $([[ $SHARED -eq 0 ]] && echo PASS || echo FAIL)" | tee -a "$LOG"
echo "  log        : ${LOG#$ROOT/}" | tee -a "$LOG"
echo "  note       : Android ABIs (.so for arm64/armv7/x86_64) need the NDK — built in CI." | tee -a "$LOG"

[[ $VET -eq 0 && $TESTS -eq 0 && $SHARED -eq 0 ]]
