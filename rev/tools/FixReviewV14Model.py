#!/usr/bin/env python3
"""Deterministic models of 0a7beb1 StorageMigration decision paths.

Only temporary files are used. This is NOT production Kotlin, Android, Room,
Media3, or a filesystem fault-injection test. Failures/interleavings are injected.
Run: python3 rev/tools/FixReviewV14Model.py
"""
import os
import tempfile
import time
from pathlib import Path

with tempfile.TemporaryDirectory(prefix="kate2-v14-review-") as root:
    root = Path(root)

    # Forward scan :435-485: candidate qualifies on extension and >0 length;
    # current is healthy-looking and lower-ranked; validatePlayable is bypassed.
    home = root / "home.ts"
    candidate = root / "1_2.m4a"
    home.write_bytes(b"H" * (64 * 1024))
    candidate.write_bytes(b"X")
    exts = ["m4a", "mp3", "ts", "m4b", "ogg", "flac", "wav"]
    current_rank = exts.index(home.suffix[1:])
    candidate_rank = exts.index(candidate.suffix[1:])
    current_is_better = current_rank < 0 or (candidate_rank >= 0 and current_rank <= candidate_rank)
    validation_called = False
    if current_is_better:
        validation_called = True  # actual validatePlayable not run in this model
    selected = home if validation_called else candidate
    assert not validation_called and selected == candidate and selected.stat().st_size == 1
    print("MODEL: higher-ranked 1-byte candidate selected without validating it")

    # placeDownloadedTrack :1036-1061: both publish operations are injected to
    # fail; same-size old file passes the post-check even though no swap occurred.
    old = root / "home.mp3"
    staged = root / "staged.mp3"
    old.write_bytes(b"O" * 128)
    staged.write_bytes(b"N" * 128)
    staged_length = staged.stat().st_size
    first_rename_succeeded = False
    copy_and_publish_succeeded = False
    assert not first_rename_succeeded and not copy_and_publish_succeeded
    reported_success = old.exists() and old.stat().st_size == staged_length
    assert reported_success and old.read_bytes() == b"O" * 128 and staged.exists()
    print("MODEL: both publishes failed, same-length old home reported as success")

    # syncBestEffort opens RandomAccessFile(path, "rw") (:323-325), which creates
    # the file if missing. Model its create-if-missing behavior with POSIX open.
    part = root / "2_3.mp3.part"
    final = root / "2_3.mp3"
    part.write_bytes(b"staged")
    final.write_bytes(b"existing-good")
    part.unlink()  # injected cleanup between completed write and sync
    fd = os.open(part, os.O_RDWR | os.O_CREAT, 0o600)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    os.replace(part, final)
    assert final.exists() and final.stat().st_size == 0
    print("MODEL: deleted part recreated by rw open and published as empty final")

    # New sweeper :341-357: suffix+age alone, no application ownership check.
    foreign = root / "foreign-work.part"
    foreign.write_text("user data", encoding="utf-8")
    old_time = time.time() - 7 * 60 * 60
    os.utime(foreign, (old_time, old_time))
    cutoff = time.time() - 6 * 60 * 60
    if foreign.name.lower().endswith((".part", ".swap")) and foreign.is_file() and 0 < foreign.stat().st_mtime <= cutoff:
        foreign.unlink()
    assert not foreign.exists()
    print("MODEL: stale foreign .part fixture matches cleanup predicate")

with tempfile.TemporaryDirectory(prefix="kate2-pr2-pool-") as root:
    root = Path(root)
    pool = root / "_audio" / "-1_1.m4a"
    home = root / "Моя музыка" / "a.m4a"
    pool.parent.mkdir()
    home.parent.mkdir()
    pool.write_bytes(b"A" * 1024)
    home.write_bytes(b"B" * 1024)
    # PoolSweep.plan at e035d61 receives only name, track id, paths and sizes.
    # Same basename/id, same extension, home outside pool and same size => deletable.
    decision_deletable = (pool.stem == "-1_1" and home.suffix == pool.suffix
                          and home.stat().st_size == pool.stat().st_size)
    assert decision_deletable and pool.read_bytes() != home.read_bytes()
    print("MODEL: PR #2 PoolSweep metadata marks different equal-size files deletable")
