#!/usr/bin/env bash
# Mutation control for the JVM test harness (rule 37, `2_V15` §2, extended in `2_V16` §2).
#
# Why: a green run proves nothing on its own — "137 passed" and "the runner never
# runs anything" look identical from the outside. This script proves the suite can
# go RED by breaking the code on purpose, one line at a time, in throwaway copies
# of the tree, and requiring the expected test to be the one that fails.
#
# It never modifies your working tree: every run happens in a fresh `git archive`
# extraction under a temp dir, so `rev/report/jvm-tests.log` in the repo is not
# touched either.
#
# Usage:
#   rev/tools/2_mutation_check.sh [git-ref]
# Default ref: origin/arena/6ff69533-kate2 — the newest branch that carries both
# the harness and the fixed code. Do not point it at a branch without the harness:
# the control would fail for the wrong reason. Mutations whose target file or line
# is absent in the chosen tree are reported as skipped, not as failures, so the
# script also runs against older refs.
# Env:
#   KOTLINC_DIR  directory of an unpacked kotlin-compiler (…/bin/kotlinc)
#                default: $HOME/.cache/tc/kt/package
#   JAVA_HOME    a JRE/JDK 17+; default: $HOME/.cache/tc/py/jdk4py/java-runtime
#
# Prerequisites (one-time, both from hosts reachable without a browser):
#   pip install --target $HOME/.cache/tc/py jdk4py==21.0.8.2
#   npm pack kotlin-compiler@2.4.21 && tar xzf kotlin-compiler-2.4.21.tgz -C $HOME/.cache/tc/kt
#
# Exit code: 0 = baseline green AND every applicable mutation reddens the expected test.
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
KOTLINC_DIR=${KOTLINC_DIR:-$HOME/.cache/tc/kt/package}
if [[ -z "${JAVA_HOME:-}" && -x "$HOME/.cache/tc/py/jdk4py/java-runtime/bin/java" ]]; then
    JAVA_HOME="$HOME/.cache/tc/py/jdk4py/java-runtime"
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" ]]; then
    echo "error: no JRE. Set JAVA_HOME (a JRE is enough; see the header)." >&2
    exit 2
fi
if [[ ! -x "$KOTLINC_DIR/bin/kotlinc" ]]; then
    echo "error: no Kotlin compiler at $KOTLINC_DIR/bin/kotlinc (set KOTLINC_DIR)." >&2
    exit 2
fi
export JAVA_HOME KOTLINC_DIR

REF=${1:-origin/arena/6ff69533-kate2}
if ! git -C "$ROOT" rev-parse --verify --quiet "$REF^{commit}" >/dev/null; then
    echo "error: ref '$REF' not found. Fetch it first:" >&2
    echo "  git fetch origin '+refs/heads/arena/*:refs/remotes/origin/arena/*'" >&2
    exit 2
fi

WORK=$(mktemp -d "${TMPDIR:-/tmp}/mutcheck.XXXXXX") || exit 2
trap 'rm -rf "$WORK"' EXIT

# --- mutation table: kind|file|old|new|expected failing test --------------------
# Fields are separated by '~' — one character, because bash IFS is a SET of characters, not a
# string. A regex in the redaction row contains '|', so '|' cannot be the separator either.
# the separator). `old` must appear exactly as written in the file of the ref being tested.
MUTATIONS=(
  'k43~app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt~if (cleaned.isNotEmpty() && cleaned.all { it == '\''.'\'' }) return "_"~// MUTATION: K-43 reverted~LibraryLayoutTest.sanitize_replaces_a_name_made_only_of_dots'
  'pbkdf2~app/src/main/java/com/katplus/app/sync/SyncCrypto.kt~const val PBKDF2_ITERATIONS = 100_000~const val PBKDF2_ITERATIONS = 100_001~SyncCryptoTest.pairingKey_matchesDocVector'
  'redact-sig~app/src/main/java/com/katplus/app/data/log/LogRedaction.kt~passwd|sig|signature~passwd|signature~LogRedactionTest.sig is masked too'
  'poolsweep-size~app/src/main/java/com/katplus/app/data/storage/PoolSweep.kt~home.size != file.size -> keepDifferent.add(file.name)~false -> keepDifferent.add(file.name)~PoolSweepTest.size mismatch is not proof and keeps both'
  'mp3retry-max~app/src/main/java/com/katplus/app/data/storage/Mp3Retry.kt~const val MAX_ATTEMPTS = 3~const val MAX_ATTEMPTS = 99~Mp3RetryTest.a permanently broken track stops being retried after MAX_ATTEMPTS launches'
  'storageaccess-legacy~app/src/main/java/com/katplus/app/data/storage/StorageAccess.kt~Action.ASK_RUNTIME~Action.GRANTED~StorageAccessTest.api 29 without grant asks the runtime dialog on first attempt'
  'cachestitch-gap~app/src/main/java/com/katplus/app/data/storage/CacheStitch.kt~Discontinuity.GAP -> "gap at byte $discontinuityAt"~Discontinuity.GAP -> "continuity not verified"~CacheStitchTest.a hole makes the plan incomplete'
)

# --- helpers ------------------------------------------------------------------

extract() {
    local dir=$1
    mkdir -p "$dir" || return 1
    ( cd "$ROOT" && git archive --format=tar "$REF" ) | tar -x -C "$dir" || return 1
    [[ -f "$dir/rev/tools/jvm/run-jvm-tests.sh" ]] || {
        echo "error: '$REF' has no rev/tools/jvm/run-jvm-tests.sh — wrong ref?" >&2
        return 1
    }
}

# harness <dir> <logfile>: run the project's own JVM harness, echo its summary line
harness() {
    local dir=$1 log=$2
    ( cd "$dir" && bash rev/tools/jvm/run-jvm-tests.sh ) >"$log" 2>&1
    local rc=$?
    grep -E '^passed=' "$log" | tail -1
    return $rc
}

# apply <dir> <kind> <file> <old> <new>: returns 0 applied, 3 not applicable, 4 failed
apply_mutation() {
    python3 - "$@" <<'PY'
import io, sys, os
d, kind, rel, old, new = sys.argv[1:6]
p = os.path.join(d, rel)
if not os.path.exists(p):
    sys.exit(3)                      # this tree predates the module
text = io.open(p, encoding="utf-8").read()
if old not in text:
    sys.exit(3)                      # the line has changed; the mutation is stale
io.open(p, "w", encoding="utf-8").write(text.replace(old, new, 1))
PY
}

fail=0

# --- 1. baseline --------------------------------------------------------------

echo "== ref: $REF"
echo "== baseline (unmodified tree)"
extract "$WORK/base" || { echo "error: extract failed" >&2; exit 2; }
BASE_SUMMARY=$(harness "$WORK/base" "$WORK/base.log")
if [[ $? -eq 0 ]]; then
    echo "   baseline: exit 0, as expected"
else
    echo "   baseline: NON-ZERO exit — the tree is not green to begin with"; fail=1
fi
BASE_PASSED=$(sed -n 's/^passed=\([0-9]\{1,\}\) failed=0$/\1/p' <<<"$BASE_SUMMARY" | tail -1)
if [[ -z "$BASE_PASSED" ]]; then
    echo "   baseline summary is not '<n> passed, 0 failed': '$BASE_SUMMARY'"; fail=1; BASE_PASSED=0
else
    echo "   baseline: $BASE_PASSED passed"
fi

# --- 2. mutations -------------------------------------------------------------

i=0
for row in "${MUTATIONS[@]}"; do
    i=$((i + 1))
    IFS='~' read -r kind rel old new expected <<<"$row"
    echo "== mutation $i: $kind  ($expected)"
    dir="$WORK/m$i"
    extract "$dir" || { echo "   extract failed"; fail=1; continue; }
    apply_mutation "$dir" "$kind" "$rel" "$old" "$new"
    case $? in
        0) ;;
        3) echo "   skipped: '$rel' or its target line is absent in this tree"; continue ;;
        *) echo "   could not apply the mutation"; fail=1; continue ;;
    esac
    LOG="$WORK/m$i.log"
    if harness "$dir" "$LOG"; then
        echo "   HARNESS STAYED GREEN — the suite does not detect this change"; fail=1; continue
    fi
    summary=$(grep -E '^passed=' "$LOG" | tail -1)
    if ! grep -qF "FAIL  $expected" "$LOG"; then
        echo "   red, but not on the expected test ($summary):"; grep -m2 "FAIL  " "$LOG" | sed 's/^/     /'
        fail=1; continue
    fi
    echo "   ok: $summary — $expected failed"
done

echo
if [[ $fail -ne 0 ]]; then
    echo "MUTATION CONTROL FAILED — do not trust a green run of this harness."
    exit 1
fi
echo "MUTATION CONTROL PASSED: baseline green ($BASE_PASSED tests), every applicable mutation reddened its expected test."
