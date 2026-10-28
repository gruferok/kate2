# Structural delimiter check for Kotlin sources (review tool, no compiler needed).
#
# Usage:  python3 rev/tools/kt_balance.py <file.kt> [<file.kt> ...]
#
# Why this exists: without a JDK / Android SDK the only mechanical check available
# on edited Kotlin is "do the delimiters still pair up". A naive regex strip of
# string literals reports FALSE failures on Kotlin, because
#   (a) a raw string may legally end with a quote -- four quotes in a row are
#       "one quote of content" + "closing delimiter", so the regex eats the
#       opening delimiter of the NEXT literal and every brace after it shifts;
#   (b) string templates contain real braces and parentheses that balance, but
#       a regex that cuts at the first inner quote loses them.
# The scanner below walks the source character by character, skips comments and
# both string flavours correctly, and prints the line of every mismatch.
#
# It proves nothing about types or semantics -- only that an edit did not lose a
# brace, a paren or a bracket.
#
# Exit code (review 2_V14 §3.5): 0 = every file balanced and no diagnostics,
# 1 = at least one diagnostic, so the tool can be used as a gate in a script.
# Diagnostics are counted, not just printed -- the printed verdict is derived
# from the counter, never from the leftover stack alone.
import sys
import io

DIAGNOSTICS = 0


def diag(msg):
    global DIAGNOSTICS
    DIAGNOSTICS += 1
    print(msg)

OPENERS = "{(["
CLOSERS = {"}": "{", ")": "(", "]": "["}


def scan(path):
    s = io.open(path, encoding="utf-8").read()
    i, n = 0, len(s)
    line = 1
    stack = []
    while i < n:
        c = s[i]
        if c == "\n":
            line += 1
            i += 1
            continue
        if c == "/" and i + 1 < n and s[i + 1] == "/":
            while i < n and s[i] != "\n":
                i += 1
            continue
        if c == "/" and i + 1 < n and s[i + 1] == "*":
            # Kotlin block comments NEST (unlike C/Java), so a flat scan to the
            # first `*/` ends the comment early and then reports braces inside
            # the still-commented region (review 2_V14 §3.5, control example 2).
            i += 2
            depth = 1
            while i < n and depth > 0:
                if s.startswith("/*", i):
                    depth += 1
                    i += 2
                    continue
                if s.startswith("*/", i):
                    depth -= 1
                    i += 2
                    continue
                if s[i] == "\n":
                    line += 1
                i += 1
            continue
        if c == '"':
            if s.startswith('"""', i):
                i += 3
                closed = False
                while i < n:
                    if s.startswith('"""', i):
                        closed = True
                        break
                    if s[i] == "\n":
                        line += 1
                    i += 1
                if not closed:
                    diag("%s:%d: unterminated raw string literal" % (path, line))
                i += 3
                # A raw string may end with a quote: consume the extras so the
                # next literal is not mistaken for the current one.
                while i < n and s[i] == '"':
                    i += 1
                continue
            i += 1
            closed = False
            while i < n:
                if s[i] == "\\":
                    i += 2
                    continue
                if s[i] == '"':
                    closed = True
                    i += 1
                    break
                if s[i] == "\n":
                    line += 1
                i += 1
            if not closed:
                diag("%s:%d: unterminated string literal" % (path, line))
            continue
        if c == "'":
            i += 1
            while i < n and s[i] != "'":
                if s[i] == "\\":
                    i += 2
                    continue
                i += 1
            i += 1
            continue
        if c in OPENERS or c in CLOSERS:
            if c in OPENERS:
                stack.append((c, line))
            else:
                want = CLOSERS[c]
                if not stack:
                    diag("%s:%d: unmatched closing %r" % (path, line, c))
                else:
                    got, ln = stack.pop()
                    if got != want:
                        diag("%s:%d: %r closes %r opened at line %d"
                             % (path, line, c, got, ln))
            i += 1
            continue
        i += 1
    for c, ln in stack:
        diag("%s: unclosed %r opened at line %d" % (path, c, ln))
    print("%s: %s" % (path, "balance ok" if not stack else "FAILED"))


for p in sys.argv[1:]:
    scan(p)

if DIAGNOSTICS:
    print("FAILED: %d diagnostic(s)" % DIAGNOSTICS)
    sys.exit(1)
print("all files balanced")
