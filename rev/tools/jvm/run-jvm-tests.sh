#!/usr/bin/env bash
# Compile and run the project's JVM-only unit tests without Gradle or Android.
#
# Why: the sandbox cannot reach services.gradle.org / dl.google.com / repo1.maven.org,
# so `./gradlew :app:testDebugUnitTest` cannot run here at all (Gradle itself, the
# Android SDK/NDK, AndroidX, Hilt, coroutines and gson all live behind those hosts).
# The harness compiles selected production sources, including the real
# VkAuthRefreshClient. Android, OkHttp, session storage, Gson and JUnit are
# test doubles here, not a substitute for the Android/Gradle integration suite.
# The refresh tests exercise the real client's transport-error branches.
#
# Usage: JAVA_HOME=<JDK/JRE> KOTLINC_DIR=<compiler> ./rev/tools/jvm/run-jvm-tests.sh
# The Gson self-test needs a Kotlin distribution containing the shaded Gson
# tokenizer (verified with kotlin-compiler 2.4.21 from npm). An alternate jar
# containing those classes can be specified via GSON_ORACLE_JAR.
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
HARNESS="$ROOT/rev/tools/jvm"
KOTLINC_DIR=${KOTLINC_DIR:-$HOME/.cache/tc/kt/package}
KOTLINC="$KOTLINC_DIR/bin/kotlinc"
KTLIB="$KOTLINC_DIR/lib/kotlin-stdlib.jar"
BUILD="$HARNESS/build"
LIBS="$HARNESS/libs"
OUT="$BUILD/classes"
LOG="$ROOT/rev/report/jvm-tests.log"

if [[ -z "${JAVA_HOME:-}" && -x "$HOME/.cache/tc/py/jdk4py/java-runtime/bin/java" ]]; then
    JAVA_HOME="$HOME/.cache/tc/py/jdk4py/java-runtime"
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
    echo "error: no Java runtime. Set JAVA_HOME." >&2
    exit 1
fi
JAVA="$JAVA_HOME/bin/java"
if [[ ! -x "$KOTLINC" ]]; then
    echo "error: no Kotlin compiler at $KOTLINC (set KOTLINC_DIR)." >&2
    exit 1
fi

PROD=(
    app/src/main/java/com/katplus/app/data/backup/BackupSpec.kt
    app/src/main/java/com/katplus/app/data/backup/LibraryExportSerializer.kt
    app/src/main/java/com/katplus/app/data/cache/SpanValidator.kt
    app/src/main/java/com/katplus/app/data/cache/DownloadFailurePolicy.kt
    app/src/main/java/com/katplus/app/data/eq/EqBand.kt
    app/src/main/java/com/katplus/app/data/log/LogRedactor.kt
    app/src/main/java/com/katplus/app/data/log/LogPayloads.kt
    app/src/main/java/com/katplus/app/data/remote/model/Friend.kt
    app/src/main/java/com/katplus/app/data/remote/model/TrackObject.kt
    app/src/main/java/com/katplus/app/data/repository/Discovery.kt
    app/src/main/java/com/katplus/app/data/repository/LibraryMerge.kt
    app/src/main/java/com/katplus/app/data/repository/MusicRepository.kt
    app/src/main/java/com/katplus/app/data/repository/PageCursor.kt
    app/src/main/java/com/katplus/app/data/repository/VkApiError.kt
    app/src/main/java/com/katplus/app/data/repository/VkApiRequest.kt
    app/src/main/java/com/katplus/app/data/repository/VkCatalogParser.kt
    app/src/main/java/com/katplus/app/data/repository/VkRetryPolicy.kt
    app/src/main/java/com/katplus/app/data/session/VkAuthRefreshClient.kt
    app/src/main/java/com/katplus/app/data/session/RefreshHttpStatus.kt
    app/src/main/java/com/katplus/app/data/session/SessionTokens.kt
    app/src/main/java/com/katplus/app/data/session/LegacyPrefsParser.kt
    app/src/main/java/com/katplus/app/data/session/LoginErrorRules.kt
    app/src/main/java/com/katplus/app/data/session/SilentRefreshCoordinator.kt
    app/src/main/java/com/katplus/app/data/session/TokenInputParser.kt
    app/src/main/java/com/katplus/app/data/session/LivenessProbeGate.kt
    app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt
    app/src/main/java/com/katplus/app/data/storage/Mp3Encoder.kt
    app/src/main/java/com/katplus/app/service/MediaCommandBus.kt
    app/src/main/java/com/katplus/app/sync/ClockSync.kt
    app/src/main/java/com/katplus/app/sync/FollowSync.kt
    app/src/main/java/com/katplus/app/sync/PairingResponder.kt
    app/src/main/java/com/katplus/app/sync/PeerConnection.kt
    app/src/main/java/com/katplus/app/sync/SyncCrypto.kt
    app/src/main/java/com/katplus/app/sync/SyncPlayerBridge.kt
    app/src/main/java/com/katplus/app/sync/SyncProtocol.kt
    app/src/main/java/com/katplus/app/ui/music/DiscoveryState.kt
    app/src/main/java/com/katplus/app/ui/music/RepeatMirror.kt
    app/src/main/java/com/katplus/app/ui/music/QueueIndexResolver.kt
)

TESTS=(
    app/src/test/java/com/katplus/app/data/backup/LibraryExportSerializerTest.kt
    app/src/test/java/com/katplus/app/data/cache/SpanValidatorTest.kt
    app/src/test/java/com/katplus/app/data/cache/DownloadFailurePolicyTest.kt
    app/src/test/java/com/katplus/app/data/log/LogRedactorTest.kt
    app/src/test/java/com/katplus/app/data/log/LogPayloadsTest.kt
    app/src/test/java/com/katplus/app/data/repository/LibraryMergeTest.kt
    app/src/test/java/com/katplus/app/data/repository/PageCursorTest.kt
    app/src/test/java/com/katplus/app/data/repository/VkApiRequestTest.kt
    app/src/test/java/com/katplus/app/data/repository/VkCatalogParserTest.kt
    app/src/test/java/com/katplus/app/data/repository/VkRetryPolicyTest.kt
    rev/tools/jvm/VkAuthRefreshClientHarnessTest.kt
    app/src/test/java/com/katplus/app/data/session/SessionTokensTest.kt
    app/src/test/java/com/katplus/app/data/session/LegacyPrefsParserTest.kt
    app/src/test/java/com/katplus/app/data/session/LoginErrorRulesTest.kt
    app/src/test/java/com/katplus/app/data/session/SilentRefreshCoordinatorTest.kt
    app/src/test/java/com/katplus/app/data/session/TokenInputParserTest.kt
    app/src/test/java/com/katplus/app/data/session/LivenessProbeGateTest.kt
    app/src/test/java/com/katplus/app/data/storage/LibraryLayoutTest.kt
    app/src/test/java/com/katplus/app/service/MediaCommandBusTest.kt
    app/src/test/java/com/katplus/app/ui/music/RepeatMirrorTest.kt
    app/src/test/java/com/katplus/app/ui/music/QueueIndexResolverTest.kt
    app/src/test/java/com/katplus/app/sync/ClockAndFollowTest.kt
    app/src/test/java/com/katplus/app/sync/PairingResponderTest.kt
    app/src/test/java/com/katplus/app/sync/SecureChannelTest.kt
    app/src/test/java/com/katplus/app/sync/SyncCryptoTest.kt
)

TEST_CLASSES=(
    com.katplus.app.data.backup.LibraryExportSerializerTest
    com.katplus.app.data.cache.SpanValidatorTest
    com.katplus.app.data.cache.DownloadFailurePolicyTest
    com.katplus.app.data.log.LogRedactorTest
    com.katplus.app.data.log.LogPayloadsTest
    com.katplus.app.data.repository.LibraryMergeTest
    com.katplus.app.data.repository.PageCursorTest
    com.katplus.app.data.repository.VkApiRequestTest
    com.katplus.app.data.repository.VkCatalogParserTest
    com.katplus.app.data.repository.VkRetryPolicyTest
    com.katplus.app.data.session.VkAuthRefreshClientHarnessTest
    com.katplus.app.data.session.SessionTokensTest
    com.katplus.app.data.session.LegacyPrefsParserTest
    com.katplus.app.data.session.LoginErrorRulesTest
    com.katplus.app.data.session.SilentRefreshCoordinatorTest
    com.katplus.app.data.session.TokenInputParserTest
    com.katplus.app.data.session.LivenessProbeGateTest
    com.katplus.app.data.storage.LibraryLayoutTest
    com.katplus.app.service.MediaCommandBusTest
    com.katplus.app.ui.music.RepeatMirrorTest
    com.katplus.app.ui.music.QueueIndexResolverTest
    com.katplus.app.sync.ClockSyncTest
    com.katplus.app.sync.FollowSyncTest
    com.katplus.app.sync.SyncCodecTest
    com.katplus.app.sync.PairingResponderTest
    com.katplus.app.sync.SecureChannelTest
    com.katplus.app.sync.SyncCryptoTest
)

run() { # run <log-file> <command...>
    local log=$1; shift
    "$@" 2>&1 | tee -a "$log"
    return "${PIPESTATUS[0]}"
}

mkdir -p "$BUILD" "$(dirname "$LOG")" "$ROOT/rev/tools/jvm/libs"
: >"$LOG"
cd "$ROOT" || exit 1

{
    echo "JVM test harness — $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "kotlinc: $("$KOTLINC" -version 2>&1)"
    echo "java   : $("$JAVA" -version 2>&1 | head -1)"
    echo "module : $(cd "$ROOT" && git rev-parse --short HEAD 2>/dev/null || echo 'no git')"
    echo
} | tee -a "$LOG"

echo "== 1/4 local dependencies" | tee -a "$LOG"
run "$LOG" python3 "$HARNESS/build-libs.py" "$KOTLINC_DIR/lib" "$LIBS" || exit 1
CORO="$LIBS/kotlinx-coroutines-core-jvm.jar"
CP_COMPILE="$KTLIB:$CORO"

echo | tee -a "$LOG"
echo "== 2/4 compiling ${#PROD[@]} production files + ${#TESTS[@]} test classes" | tee -a "$LOG"
rm -rf "$OUT"; mkdir -p "$OUT"
SOURCES=("$HARNESS"/refresh-shim/*.kt "$HARNESS"/shim/org/junit/*.kt "$HARNESS"/compat/com/google/gson/*.kt
         "$HARNESS"/compat/com/google/gson/annotations/*.kt "$HARNESS"/compat/android/*.kt
         "$HARNESS/TestRunner.kt" "$HARNESS/GsonCompatSelfTest.kt" "${PROD[@]}" "${TESTS[@]}")
if ! run "$LOG" "$KOTLINC" -nowarn -cp "$CP_COMPILE" -d "$OUT" "${SOURCES[@]}"; then
    echo "COMPILE FAILED — see $LOG" | tee -a "$LOG"
    exit 1
fi
echo "  ok: $(find "$OUT" -name '*.class' | wc -l) classes" | tee -a "$LOG"

echo | tee -a "$LOG"
echo "== 3/4 gson compat vs gson's own tokenizer" | tee -a "$LOG"
ORACLE=${GSON_ORACLE_JAR:-$KOTLINC_DIR/lib/kotlin-main-kts.jar}
if ! python3 - "$ORACLE" <<'PYORACLE'
import sys, zipfile
try:
    with zipfile.ZipFile(sys.argv[1]) as jar:
        required = ('org/jetbrains/kotlin/com/google/gson/stream/JsonReader.class',
                    'org/jetbrains/kotlin/com/google/gson/internal/Streams.class')
        if not all(name in jar.namelist() for name in required):
            raise ValueError('shaded Gson tokenizer missing')
except (OSError, zipfile.BadZipFile, ValueError) as e:
    print(f'Gson oracle unavailable in {sys.argv[1]}: {e}; use Kotlin 2.4.21 or set GSON_ORACLE_JAR', file=sys.stderr)
    sys.exit(1)
PYORACLE
then
    echo "Gson oracle check failed" | tee -a "$LOG"
    SELFTEST=1
else
    run "$LOG" "$JAVA" -cp "$OUT:$KTLIB:$CORO:$ORACLE" GsonCompatSelfTestKt
    SELFTEST=$?
fi

echo | tee -a "$LOG"
echo "== 4/4 project unit tests" | tee -a "$LOG"
run "$LOG" "$JAVA" -cp "$OUT:$KTLIB:$CORO" TestRunnerKt "${TEST_CLASSES[@]}"
UNIT=${PIPESTATUS[0]}

echo | tee -a "$LOG"
echo "== summary" | tee -a "$LOG"
echo "  gson compat self-test: $([[ $SELFTEST -eq 0 ]] && echo PASS || echo FAIL)" | tee -a "$LOG"
echo "  project unit tests   : $([[ $UNIT -eq 0 ]] && echo PASS || echo FAIL)" | tee -a "$LOG"
echo "  log                  : ${LOG#$ROOT/}" | tee -a "$LOG"

[[ $SELFTEST -eq 0 && $UNIT -eq 0 ]]
