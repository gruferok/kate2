#!/usr/bin/env python3
"""Model shared <id>.ts.part race in fix commit 18262ed, not Android code.

Run: python3 rev/tools/FixReviewTempRaceProbe.py
Creates and deletes only a temporary directory; imposes an interleaving rather
than assuming a race happened in the app. Linux unlink/rename semantics only.
"""
import os
import tempfile
from pathlib import Path

with tempfile.TemporaryDirectory(prefix="kate2-part-race-") as tmp:
    part = Path(tmp) / "123.ts.part"
    final = Path(tmp) / "123.ts"
    # A and B both passed the pool probe and start porting the same track.
    with part.open("wb") as writer_a:
        writer_a.write(b"A" * 70000)
        writer_a.flush()
        # B's 'if part.exists(): part.delete()' unlinks A's still-open file.
        part.unlink()
        with part.open("wb") as writer_b:
            writer_b.write(b"B" * 70000)
            writer_b.flush()
            # A closes its own descriptor, as the production .use block does,
            # then renames the shared PATH. The path now names B's still-open,
            # incomplete file, not A's unlinked file.
            writer_a.close()
            os.rename(part, final)
            before = final.stat().st_size
            writer_b.write(b"B" * 70000)
            writer_b.flush()
            after = final.stat().st_size
            assert (before, after) == (70000, 140000)
            assert final.read_bytes() == b"B" * 140000
            print(f"MODEL: published path grew after rename: {before} -> {after}")
            print("Both writers use same part path; Android/FUSE not tested")
