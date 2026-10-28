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
import sys
import io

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
            i += 2
            while i + 1 < n and not (s[i] == "*" and s[i + 1] == "/"):
                if s[i] == "\n":
                    line += 1
                i += 1
            i += 2
            continue
        if c == '"':
            if s.startswith('"""', i):
                i += 3
                while i < n and not s.startswith('"""', i):
                    if s[i] == "\n":
                        line += 1
                    i += 1
                i += 3
                # A raw string may end with a quote: consume the extras so the
                # next literal is not mistaken for the current one.
                while i < n and s[i] == '"':
                    i += 1
                continue
            i += 1
            while i < n and s[i] != '"':
                if s[i] == "\\":
                    i += 2
                    continue
                if s[i] == "\n":
                    line += 1
                i += 1
            i += 1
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
                    print("%s:%d: unmatched closing %r" % (path, line, c))
                else:
                    got, ln = stack.pop()
                    if got != want:
                        print("%s:%d: %r closes %r opened at line %d"
                              % (path, line, c, got, ln))
            i += 1
            continue
        i += 1
    for c, ln in stack:
        print("%s: unclosed %r opened at line %d" % (path, c, ln))
    print("%s: %s" % (path, "balance ok" if not stack else "FAILED"))


for p in sys.argv[1:]:
    scan(p)
