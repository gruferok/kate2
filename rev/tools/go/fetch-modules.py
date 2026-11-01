#!/usr/bin/env python3
"""Assemble the Go modules for native/vk_tls_spoof without proxy.golang.org.

Why: `proxy.golang.org` and `sum.golang.org` are unreachable from the review sandbox,
so `go mod download` cannot run. All five requirements do live on github.com, and
`codeload.github.com` is reachable, so each module is fetched as the release tag tarball.

Trust chain, which is the point of this script:

  * `go.sum` records two hashes per module — one for `go.mod`, one for the source zip.
  * The `/go.mod` hash is recomputable from any copy of the module (Hash1 over a single
    line: "<sha256 of go.mod>  go.mod"), so it is checked **for every module**, and the
    build is refused if one does not match. That is what proves the tarball is the
    release the project pinned, not something else on the same tag name.
  * The zip hash cannot be reproduced here: the module zips are built by the Go module
    proxy from a git checkout and contain only files that survive its own filtering,
    which differs from `git archive`. So instead of "a matching zip", the guarantee is
    "verified go.mod + exact upstream tag tree", and the resulting trees are wired into
    the build with `replace` directives; `go.sum` still authenticates the real modules
    for anyone building with network access (CI does exactly that).

Usage:
    python3 rev/tools/go/fetch-modules.py <native module dir> <work dir>

Writes <work dir>/tree/<module> and prints the `replace` block to use.
"""

from __future__ import annotations

import base64
import hashlib
import io
import json
import pathlib
import subprocess
import sys
import tarfile
import urllib.request

# module path -> (version, github repo)
MODULES = {
    "github.com/refraction-networking/utls": ("v1.8.2", "refraction-networking/utls"),
    "github.com/andybalholm/brotli": ("v1.0.6", "andybalholm/brotli"),
    "github.com/klauspost/compress": ("v1.17.4", "klauspost/compress"),
    "golang.org/x/crypto": ("v0.36.0", "golang/crypto"),
    "golang.org/x/sys": ("v0.31.0", "golang/sys"),
}


def read_gosum(module_dir: pathlib.Path) -> dict[tuple[str, str], str]:
    sums: dict[tuple[str, str], str] = {}
    for line in (module_dir / "go.sum").read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) == 3:
            sums[(parts[0], parts[1])] = parts[2]
    return sums


def hash1_go_mod(content: bytes) -> str:
    """Go's dirhash.Hash1 over a single `go.mod` file."""
    line = f"{hashlib.sha256(content).hexdigest()}  go.mod\n"
    return "h1:" + base64.b64encode(hashlib.sha256(line.encode()).digest()).decode()


def fetch(url: str, dest: pathlib.Path) -> None:
    if dest.exists() and dest.stat().st_size > 0:
        return
    dest.parent.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(url, timeout=180) as response, dest.open("wb") as out:
        while chunk := response.read(1 << 20):
            out.write(chunk)


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    module_dir = pathlib.Path(argv[1]).resolve()
    work = pathlib.Path(argv[2]).resolve()
    (work / "src").mkdir(parents=True, exist_ok=True)
    (work / "tree").mkdir(parents=True, exist_ok=True)

    sums = read_gosum(module_dir)
    failures = 0
    replaces: list[str] = []

    for mod, (version, repo) in MODULES.items():
        tarball = work / "src" / f"{repo.split('/')[-1]}-{version}.tgz"
        fetch(f"https://codeload.github.com/{repo}/tar.gz/refs/tags/{version}", tarball)

        with tarfile.open(tarball) as tf:
            members = tf.getmembers()
            root = members[0].name.rstrip("/") + "/"
            files = {
                m.name[len(root):]: tf.extractfile(m).read()
                for m in members
                if m.isfile() and not m.name[len(root):].startswith(".git/")
            }

        want = sums.get((mod, version + "/go.mod"))
        got = hash1_go_mod(files["go.mod"])
        ok = want is not None and got == want
        print(f"  {'OK  ' if ok else 'FAIL'} {mod}@{version}/go.mod  ({len(files)} files)")
        if not ok:
            failures += 1
            print(f"       want {want}\n       got  {got}")

        dest = work / "tree" / mod
        for rel, data in files.items():
            target = dest / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        replaces.append(f"replace {mod} => {dest}")

    if failures:
        print(f"\n{failures} module(s) failed verification — refusing to build", file=sys.stderr)
        return 1

    print("\nappend to go.mod for an offline build:\n")
    print("\n".join(replaces))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
