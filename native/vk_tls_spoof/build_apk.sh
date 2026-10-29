#!/usr/bin/env bash
# Convenience wrapper: build the debug APK with the JNI library in place.
#
# This used to hard-code "C:/Program Files/Android/Android Studio/jbr" and therefore only
# worked on one Windows machine. JAVA_HOME now comes from the environment, and the Go
# library is rebuilt first so the APK can never carry a stale .so built from older source.
set -euo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)

if [[ -z "${JAVA_HOME:-}" ]]; then
    echo "error: JAVA_HOME is not set (needs a JDK 21)." >&2
    exit 1
fi

"$HERE/compile_all.sh"
cd "$REPO"
exec ./gradlew assembleDebug "$@"
