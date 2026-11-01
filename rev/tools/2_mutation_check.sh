#!/usr/bin/env bash
# Mutation control for the JVM test harness (rule 37, `2_V15` §2).
#
# Why: a green run proves nothing on its own — "78 passed" and "the runner never
# runs anything" look identical from the outside. This script proves the suite can
# go RED by breaking the code on purpose, one line at a time, in throwaway copies
# of the tree, and requiring exactly one failure each time.
#
# It never modifies your working tree: every run happens in a fresh `git archive`
# extraction under a temp dir, so `rev/report/jvm-tests.log` in the repo is not
# touched either.
#
# Usage:
#   rev/tools/2_mutation_check.sh [git-ref]
# Default ref: origin/arena/9219699d-kate2 — the branch that carries BOTH the
# harness (rev/tools/jvm/) and the fixed code. Do not point it at a branch without
# the harness: the control would fail for the wrong reason.
# Env:
#   KOTLINC_DIR  directory of an unpacked kotlin-compiler (…/bin/kotlinc)
#                default: $HOME/.cache/tc/kt/package
#   JAVA_HOME    a JRE/JDK 17+; default: $HOME/.cache/tc/py/jdk4py/java-runtime
#
# Prerequisites (one-time, both from hosts that are reachable without a browser):
#   pip install --target $HOME/.cache/tc/py jdk4py==21.0.8.2
#   npm pack kotlin-compiler@2.4.21 && tar xzf kotlin-compiler-2.4.21.tgz -C $HOME/.cache/tc/kt
#
# Exit code: 0 = baseline green AND both mutations redden it by exactly one test.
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

REF=${1:-origin/arena/9219699d-kate2}
if ! git -C "$ROOT" rev-parse --verify --quiet "$REF^{commit}" >/dev/null; then
    echo "error: ref '$REF' not found. Fetch it first:" >&2
    echo "  git fetch origin '+refs/heads/arena/*:refs/remotes/origin/arena/*'" >&2
    exit 2
fi

WORK=$(mktemp -d "${TMPDIR:-/tmp}/mutcheck.XXXXXX") || exit 2
trap 'rm -rf "$WORK"' EXIT

# --- helpers ------------------------------------------------------------------

# extract <dir>: a copy of HEAD that the harness can build in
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

# mutate <dir> <python-replacement-script>: apply one textual mutation
mutate() {
    python3 - "$1" "$2" <<'PY'
import io, sys, pathlib
root, kind = pathlib.Path(sys.argv[1]), sys.argv[2]
if kind == "k43":          # revert the K-43 fix: a name of only dots escapes the folder again
    p = root / "app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt"
    old = 'if (cleaned.isNotEmpty() && cleaned.all { it == \'.\' }) return "_"'
    new = '// MUTATION: K-43 reverted'
else:                      # K-26: move the PBKDF2 iteration count by one
    p = root / "app/src/main/java/com/katplus/app/sync/SyncCrypto.kt"
    old = 'const val PBKDF2_ITERATIONS = 100_000'
    new = 'const val PBKDF2_ITERATIONS = 100_001'
text = io.open(p, encoding="utf-8").read()
if old not in text:
    sys.exit("mutation target not found in %s" % p)
io.open(p, "w", encoding="utf-8").write(text.replace(old, new, 1))
PY
}

fail=0

# --- 1. baseline --------------------------------------------------------------

echo "== ref: $REF"
echo "== baseline (unmodified tree)"
extract "$WORK/base" || { echo "error: extract failed" >&2; exit 2; }
if harness "$WORK/base" "$WORK/base.log"; then
    echo "   baseline: exit 0, as expected"
else
    echo "   baseline: NON-ZERO exit — the tree is not green to begin with"; fail=1
fi

# --- 2. two mutations, each must redden exactly one test ----------------------

check_mutation() { # check_mutation <kind> <human name> <expected failing test>
    local kind=$1 name=$2 expected=$3 dir="$WORK/$1"
    echo "== mutation: $name"
    extract "$dir" || { echo "error: extract failed" >&2; fail=1; return; }
    if ! mutate "$dir" "$kind"; then
        echo "   could not apply the mutation"; fail=1; return
    fi
    if harness "$dir" "$WORK/$kind.log"; then
        echo "   HARNESS STAYED GREEN — the suite does not detect this change"; fail=1; return
    fi
    local summary
    summary=$(grep -E '^passed=' "$WORK/$kind.log" | tail -1)
    if [[ "$summary" != "passed=77 failed=1" ]]; then
        echo "   unexpected summary: '$summary' (want passed=77 failed=1)"; fail=1; return
    fi
    if ! grep -q "FAIL  $expected" "$WORK/$kind.log"; then
        echo "   the failure is not the expected test ($expected)"; fail=1; return
    fi
    echo "   ok: $summary, exactly $expected failed"
}

check_mutation k43   "K-43 reverted (a name of only dots)"   "LibraryLayoutTest.sanitize_replaces_a_name_made_only_of_dots"
check_mutation pbkdf2 "PBKDF2_ITERATIONS 100000 -> 100001"    "SyncCryptoTest.pairingKey_matchesDocVector"

echo
if [[ $fail -ne 0 ]]; then
    echo "MUTATION CONTROL FAILED — do not trust a green run of this harness."
    exit 1
fi
echo "MUTATION CONTROL PASSED: baseline green, both mutations red with exactly one failing test."
