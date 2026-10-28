#!/bin/sh
# Build and run apksigner from an already-extracted apksig source tree.
# Usage: sh rev/tools/verify_apksig_source.sh /path/to/apksig [path/to/app.apk]
# Requires Java, javac and a trusted apksig source tree. Does not modify the APK.
# Conscrypt is deliberately unavailable: the stub makes the unmodified CLI's
# existing UnsatisfiedLinkError fallback select the JVM's standard providers.
set -eu
if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    echo "Usage: sh $0 /path/to/apksig [path/to/app.apk]" >&2
    exit 2
fi
src=$1
apk=${2:-delivery/mobile/kate2-mobile.apk}
if [ ! -f "$src/src/apksigner/java/com/android/apksigner/ApkSignerTool.java" ] || [ ! -f "$apk" ]; then
    echo "Missing apksig source tree or APK" >&2
    exit 2
fi
work=$(mktemp -d "${TMPDIR:-/tmp}/kate2-apksig-check.XXXXXXXX")
trap 'rm -rf "$work"' EXIT HUP INT TERM
mkdir -p "$work/classes" "$work/stub/org/conscrypt"
cat > "$work/stub/org/conscrypt/OpenSSLProvider.java" <<'JAVA'
package org.conscrypt;
public final class OpenSSLProvider extends java.security.Provider {
    public OpenSSLProvider() {
        super("UnavailableConscrypt", "0", "No native conscrypt in this test");
        throw new UnsatisfiedLinkError("Conscrypt intentionally unavailable");
    }
}
JAVA
# Quote argfile entries so paths containing spaces remain single arguments.
find "$src/src/main/java" "$src/src/apksigner/java" -name '*.java' | \
    sed 's/\\/\\\\/g; s/"/\\"/g; s/^/"/; s/$/"/' > "$work/sources.txt"
"${JAVAC:-javac}" -source 8 -target 8 -d "$work/classes" @"$work/sources.txt" \
    "$work/stub/org/conscrypt/OpenSSLProvider.java"
"${JAVA:-java}" -cp "$work/classes:$src/src/apksigner/java" \
    com.android.apksigner.ApkSignerTool verify --verbose --print-certs "$apk"
