#!/usr/bin/env python3
"""Cross-check a delivered APK's v2 SHA-256 digest and one signature algorithm.

Not a general APK verifier: no Android policy, certificate trust, ZIP structure,
other signature algorithms, or interpretation of extra signer fields is checked.
Requires Python 3 and OpenSSL. Reads the complete APK into memory.
"""

import hashlib
import os
import struct
import subprocess
import sys
import tempfile


def require(condition, message):
    if not condition:
        raise ValueError(message)


def u32(buf):
    require(len(buf) == 4, "invalid uint32")
    return struct.unpack("<I", buf)[0]


def u64(buf):
    require(len(buf) == 8, "invalid uint64")
    return struct.unpack("<Q", buf)[0]


def lp(buf, pos=0):
    size = u32(buf[pos : pos + 4])
    end = pos + 4 + size
    require(end <= len(buf), "length-prefixed field is truncated")
    return buf[pos + 4 : end], end


def records(buf):
    pos = 0
    while pos < len(buf):
        record, pos = lp(buf, pos)
        yield record


def check(path):
    with open(path, "rb") as source:
        data = source.read()
    n = len(data)
    eocd = data.rfind(b"PK\x05\x06", max(0, n - 65557))
    require(eocd >= 0 and eocd + 22 <= n, "EOCD not found")
    require(eocd + 22 + struct.unpack_from("<H", data, eocd + 20)[0] == n,
            "unexpected end of ZIP")
    cd = struct.unpack_from("<I", data, eocd + 16)[0]
    require(cd >= 24 and cd <= eocd and data[cd - 16 : cd] == b"APK Sig Block 42",
            "APK Signing Block not found")
    size = u64(data[cd - 24 : cd - 16])
    start = cd - size - 8
    require(start >= 0 and u64(data[start : start + 8]) == size,
            "inconsistent signing block size")
    pairs = {}
    pos = start + 8
    while pos < cd - 24:
        length = u64(data[pos : pos + 8])
        pos += 8
        require(length >= 4 and pos + length <= cd - 24, "invalid signing pair")
        ident = u32(data[pos : pos + 4])
        require(ident not in pairs, "duplicate signing-pair ID")
        pairs[ident] = data[pos + 4 : pos + length]
        pos += length
    require(pos == cd - 24 and 0x7109871A in pairs, "missing v2 signing block")
    signers_blob, end = lp(pairs[0x7109871A])
    require(end == len(pairs[0x7109871A]), "unexpected v2 block suffix")
    signers = list(records(signers_blob))
    require(signers, "no v2 signers")

    # APK v2 chunked digest: signing block omitted, EOCD directory offset
    # virtually replaced with the offset at which the signing block begins.
    patched_eocd = bytearray(data[eocd:])
    struct.pack_into("<I", patched_eocd, 16, start)
    chunks = []
    for section in (memoryview(data)[:start], memoryview(data)[cd:eocd], memoryview(patched_eocd)):
        for offset in range(0, len(section), 1024 * 1024):
            chunk = section[offset : offset + 1024 * 1024]
            chunks.append(hashlib.sha256(b"\xa5" + struct.pack("<I", len(chunk)) + chunk).digest())
    computed = hashlib.sha256(b"\x5a" + struct.pack("<I", len(chunks)) + b"".join(chunks)).digest()
    print(f"v2 signers: {len(signers)}; chunks: {len(chunks)}")
    print(f"content SHA-256: {computed.hex()}")

    for index, signer in enumerate(signers):
        signed, pos = lp(signer)
        signatures, pos = lp(signer, pos)
        public_key, pos = lp(signer, pos)
        require(pos == len(signer), "unexpected signer suffix")
        digests, pos = lp(signed)
        certificates, pos = lp(signed, pos)
        attributes, pos = lp(signed, pos)  # Additional attributes are not interpreted.
        print(f"signer {index}: signer={len(signer)}, signed-data={len(signed)}, "
              f"signatures={len(signatures)}, public-key={len(public_key)} bytes")
        print(f"signer {index}: digests={len(digests)}, certificates={len(certificates)}, "
              f"attributes={len(attributes)}, trailing={len(signed) - pos} bytes")
        digests_by_id = {}
        signatures_by_id = {}
        for buf, target in ((digests, digests_by_id), (signatures, signatures_by_id)):
            for rec in records(buf):
                ident = u32(rec[:4])
                value, end = lp(rec, 4)
                require(end == len(rec) and ident not in target, "invalid algorithm record")
                target[ident] = value
        certs = list(records(certificates))
        require(certs, "no signer certificate")
        alg = 0x0103  # RSASSA-PKCS1-v1_5 with SHA-256
        require(alg in digests_by_id and alg in signatures_by_id, "0x0103 not present")
        matches = digests_by_id[alg] == computed
        print(f"signer {index}: algorithm 0x0103 content digest matches: {matches}")
        with tempfile.TemporaryDirectory() as directory:
            for name, value in (("cert.der", certs[0]), ("pub.der", public_key),
                                ("data", signed), ("sig", signatures_by_id[alg])):
                with open(os.path.join(directory, name), "wb") as out:
                    out.write(value)
            cert_pem = subprocess.check_output(
                ["openssl", "x509", "-inform", "DER", "-in", directory + "/cert.der", "-pubkey", "-noout"])
            cert_key = subprocess.check_output(["openssl", "pkey", "-pubin", "-outform", "DER"], input=cert_pem)
            print(f"signer {index}: embedded public key matches certificate: {public_key == cert_key}")
            pub_pem = subprocess.check_output(
                ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", directory + "/pub.der", "-outform", "PEM"])
            with open(directory + "/pub.pem", "wb") as out:
                out.write(pub_pem)
            result = subprocess.run(
                ["openssl", "dgst", "-sha256", "-verify", directory + "/pub.pem", "-signature",
                 directory + "/sig", directory + "/data"], capture_output=True, text=True)
            print(f"signer {index}: signature: {result.stdout.strip()}; exit={result.returncode}")
            require(matches and public_key == cert_key and result.returncode == 0,
                    "digest, public key, or signature mismatch")


def main():
    if len(sys.argv) > 2 or (len(sys.argv) == 2 and sys.argv[1] in ("-h", "--help")):
        print("Usage: python3 rev/tools/verify_apk_v2_sha256.py [APK]")
        return 0 if len(sys.argv) == 2 else 2
    try:
        check(sys.argv[1] if len(sys.argv) == 2 else "delivery/mobile/kate2-mobile.apk")
        return 0
    except (OSError, ValueError, struct.error, subprocess.CalledProcessError) as error:
        print(f"verification failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
