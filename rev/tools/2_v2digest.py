#!/usr/bin/env python3
"""Проверка APK Signature Scheme v2 (CHUNKED_SHA256) без apksigner.

Агент №2, раунд V6. Воспроизводит digest содержимого, записанный в `signed_data`,
и (отдельно, через openssl) подпись над `signed_data`.

Запуск:
    python3 rev/tools/2_v2digest.py delivery/mobile/kate2-mobile.apk

Правило разбиения на чанки (именно здесь расходятся реализации):
  * три секции считаются РАЗДЕЛЬНО, границы чанков не пересекают секции:
      1) байты от первого local file header до начала APK Signing Block
         (сам блок в содержимое НЕ входит);
      2) central directory целиком;
      3) EOCD, в котором поле "offset of central directory" заменено на
         смещение начала APK Signing Block;
  * внутри каждой секции чанки по 1 MiB, digest чанка = SHA256(0xa5 || u32le(len) || chunk);
  * итог = SHA256(0x5a || u32le(ОБЩЕЕ число чанков) || все digest'ы чанков подряд).

Если склеить три секции в один поток и резать по 1 MiB подряд, чанков будет 44 вместо 46
и digest не совпадёт — это не признак подмены файла, а другая конвенция границ.
"""
import hashlib
import struct
import sys

CHUNK = 1 << 20
APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A


def lp(buf, off):
    n = struct.unpack_from("<I", buf, off)[0]
    return buf[off + 4:off + 4 + n], off + 4 + n


def find_v2_block(data):
    eocd_pos = data.rfind(b"PK\x05\x06")
    if eocd_pos < 0:
        raise SystemExit("EOCD не найден")
    cd_size, cd_off = struct.unpack_from("<II", data, eocd_pos + 12)
    sb_end = cd_off
    if data[sb_end - 16:sb_end] != APK_SIG_BLOCK_MAGIC:
        raise SystemExit("нет APK Signing Block — APK подписан только v1 или не подписан")
    size2 = struct.unpack_from("<Q", data, sb_end - 24)[0]
    sb_start = sb_end - size2 - 8
    size1 = struct.unpack_from("<Q", data, sb_start)[0]
    if size1 != size2:
        raise SystemExit("размеры блоков не совпадают")
    pos, pairs = sb_start + 8, {}
    while pos < sb_end - 24:
        ln = struct.unpack_from("<Q", data, pos)[0]
        pid = struct.unpack_from("<I", data, pos + 8)[0]
        pairs[pid] = data[pos + 12:pos + 8 + ln]
        pos += 8 + ln
    return pairs, sb_start, sb_end, cd_off, cd_size, eocd_pos


def main(path):
    data = open(path, "rb").read()
    pairs, sb_start, sb_end, cd_off, cd_size, eocd_pos = find_v2_block(data)
    print("блоки:", ", ".join(hex(p) for p in pairs))
    if V2_BLOCK_ID not in pairs:
        raise SystemExit("v2-блок (0x7109871a) отсутствует")

    signers, _ = lp(pairs[V2_BLOCK_ID], 0)
    signer, _ = lp(signers, 0)
    signed_data, off = lp(signer, 0)
    signatures, off = lp(signer, off)
    _, off = lp(signer, off)  # public key (сверяется через сертификат)

    sd_digests, o = lp(signed_data, 0)
    certs_blob, o = lp(signed_data, o)
    _, o = lp(signed_data, o)  # additional attributes
    # Три поля выше описаны схемой v2; если курсор не дошёл до конца
    # signed_data, в блоке есть ещё байты, которых схема не описывает.
    # На поставляемом APK это 4 нулевых байта (804 -> 808): для нас это
    # повод сказать об этом вслух, а не молча проглотить (V10 §2).
    if o != len(signed_data):
        print("ВНИМАНИЕ: signed_data = %d Б, три поля кончаются на %d, хвост %d Б: %s"
              % (len(signed_data), o, len(signed_data) - o, signed_data[o:].hex()))

    expected = {}
    p = 0
    while p < len(sd_digests):
        rec, p = lp(sd_digests, p)
        alg = struct.unpack_from("<I", rec, 0)[0]
        dg, _ = lp(rec, 4)
        expected[alg] = dg

    p, sigs = 0, []
    while p < len(signatures):
        rec, p = lp(signatures, p)
        alg = struct.unpack_from("<I", rec, 0)[0]
        sig, _ = lp(rec, 4)
        sigs.append((alg, sig))
    print("алгоритмы подписи:", ", ".join(hex(a) for a, _ in sigs))

    # секция 1: от первого local header до начала signing block
    idx = data.find(b"PK\x03\x04")
    sec1 = data[idx:sb_start]
    sec2 = data[cd_off:cd_off + cd_size]
    eocd = bytearray(data[eocd_pos:])
    struct.pack_into("<I", eocd, 16, sb_start)
    sec3 = bytes(eocd)

    digests = []
    for sec in (sec1, sec2, sec3):
        for i in range(0, len(sec), CHUNK):
            c = sec[i:i + CHUNK]
            digests.append(hashlib.sha256(b"\xa5" + struct.pack("<I", len(c)) + c).digest())
    top = hashlib.sha256(b"\x5a" + struct.pack("<I", len(digests)) + b"".join(digests)).hexdigest()

    ALG = 0x0103  # RSASSA-PKCS1-v1_5 + SHA-256, без verity
    exp = expected.get(ALG)
    print("чанков:", len(digests))
    print("в signed_data:", exp.hex() if exp else "нет")
    print("вычислено:    ", top)
    ok = exp is not None and top == exp.hex()
    print("digest совпал:", ok)

    # сертификат и подпись — на диск, для openssl
    cert, _ = lp(certs_blob, 0)
    open("/tmp/agent2_cert0.der", "wb").write(cert)
    open("/tmp/agent2_signed_data.bin", "wb").write(signed_data)
    for alg, sig in sigs:
        if alg == ALG:
            open("/tmp/agent2_sig.bin", "wb").write(sig)
    print("далее: openssl x509 -inform DER -in /tmp/agent2_cert0.der -pubkey -noout > /tmp/agent2_pub.pem")
    print("       openssl dgst -sha256 -verify /tmp/agent2_pub.pem -signature /tmp/agent2_sig.bin /tmp/agent2_signed_data.bin")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "delivery/mobile/kate2-mobile.apk"))
