#!/usr/bin/env python3
"""Fetch the one third-party JAR the sandbox cannot download, from the Kotlin compiler.

`rev/tools/jvm/run-jvm-tests.sh` needs `kotlinx-coroutines-core` on the classpath:
`MediaCommandBus` (and `PeerConnection`) use `MutableSharedFlow`/`Channel`.

Maven Central, `repo1.maven.org`, `dl.google.com` and GitHub release assets are all
unreachable here, but the official Kotlin compiler distribution ships the genuine
artifact at `<kotlinc>/lib/kotlinx-coroutines-core-jvm.jar`. It is copied verbatim —
no repackaging, no rewriting — and its SHA-256 is recorded next to it.

Gson is handled differently: the copy embedded in the compiler is shaded *and
shrunken* (no `toJson`, no public constructors), so it cannot stand in for the real
library. `../compat/com/google/gson/` therefore contains a purpose-built
implementation of the API surface this repository uses; see `GsonCompatSelfTest.kt`
for how it is checked against gson's own tokenizer.

Usage: python3 rev/tools/jvm/build-libs.py <kotlin-compiler-lib-dir> <out-dir>
"""

from __future__ import annotations

import hashlib
import pathlib
import sys


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    lib_dir = pathlib.Path(argv[1]).resolve()
    out_dir = pathlib.Path(argv[2]).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    source = lib_dir / "kotlinx-coroutines-core-jvm.jar"
    if not source.is_file():
        print(f"missing {source} — run this with a Kotlin compiler distribution", file=sys.stderr)
        return 1

    target = out_dir / source.name
    target.write_bytes(source.read_bytes())
    print(f"  coroutines: {target.name} ({target.stat().st_size // 1024} KiB, copied unmodified)")

    (out_dir / "PROVENANCE.txt").write_text(
        "Local stand-in for Maven Central, which is unreachable from this sandbox.\n"
        "\n"
        f"{target.name}\n"
        f"  origin : <kotlinc>/lib/{source.name} (official artifact, unmodified)\n"
        f"  sha256 : {sha256(target)}\n"
        "\n"
        "gson is not listed: no usable copy exists here. The compiler's embedded gson\n"
        "is shaded and shrunken (no toJson, no public constructors), and building gson\n"
        "from source needs javac, which this environment cannot provide.\n"
        "com.google.gson is therefore implemented in ../compat/ and cross-checked\n"
        "against gson's own tokenizer by ../GsonCompatSelfTest.kt.\n",
        encoding="utf-8",
    )
    print(f"  provenance -> {out_dir / 'PROVENANCE.txt'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
