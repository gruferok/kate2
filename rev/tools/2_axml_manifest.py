#!/usr/bin/env python3
"""Дамп бинарного AndroidManifest.xml из APK без aapt/apkanalyzer.

Агент №2, раунд V7. Нужен, чтобы проверять атрибуты, которых нет в исходном
манифесте и которые ставит build type (`android:debuggable`), а также чтобы
сверять, на какие ресурсы ссылаются `fullBackupContent` и `dataExtractionRules`.

Запуск:
    python3 rev/tools/2_axml_manifest.py delivery/mobile/kate2-mobile.apk [имя_файла]

Печатает только элементы из INTERESTING и только «интересные» атрибуты.
Ссылки на ресурсы печатаются как @0xXXXXXXXX (значение из typed data, не индекс
в resource map).
"""
import struct
import sys
import zipfile

INTERESTING = {
    "manifest", "uses-sdk", "application", "activity", "service", "receiver",
    "provider", "intent-filter", "data", "uses-permission",
}
ATTRS = {
    "package", "versionCode", "versionName", "compileSdkVersion", "minSdkVersion",
    "targetSdkVersion", "name", "debuggable", "allowBackup", "fullBackupContent",
    "dataExtractionRules", "extractNativeLibs", "exported", "scheme", "host",
    "path", "autoVerify", "networkSecurityConfig", "usesCleartextTraffic",
}
ATTR_RES = {"fullBackupContent", "dataExtractionRules", "networkSecurityConfig"}


def parse_axml(b):
    typ, hsize, _size = struct.unpack_from("<HHI", b, 0)
    if typ != 0x0003:
        raise SystemExit("не AXML: тип %#x" % typ)
    pos, strings, out = hsize, [], []
    while pos < len(b):
        ctype, chsize, csize = struct.unpack_from("<HHI", b, pos)
        if csize == 0:
            break
        if ctype == 0x0001:  # string pool
            cnt, _st, flags, sstart, _sy = struct.unpack_from("<IIIII", b, pos + 8)
            utf8 = (flags & (1 << 8)) != 0
            base = pos + sstart
            for off in struct.unpack_from("<%dI" % cnt, b, pos + 28):
                p = base + off
                if utf8:
                    n = b[p]
                    p += 1
                    if n & 0x80:
                        p += 1
                    n2 = b[p]
                    p += 1
                    if n2 & 0x80:
                        n2 = ((n2 & 0x7F) << 8) | b[p]
                        p += 1
                    strings.append(b[p:p + n2].decode("utf-8", "replace"))
                else:
                    n = struct.unpack_from("<H", b, p)[0]
                    p += 2
                    if n & 0x8000:
                        n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", b, p)[0]
                        p += 2
                    strings.append(b[p:p + 2 * n].decode("utf-16-le", "replace"))
        elif ctype == 0x0102:  # start element
            name = struct.unpack_from("<I", b, pos + chsize + 4)[0]
            attr_start, _asz, attr_count = struct.unpack_from("<HHH", b, pos + chsize + 8)
            attrs = []
            ap = pos + chsize + attr_start
            for i in range(attr_count):
                _ns, aname, _raw, _asz2, _r0, atype, adata = struct.unpack_from("<iIiHBBI", b, ap + i * 20)
                attrs.append((strings[aname] if aname < len(strings) else str(aname), atype, adata))
            out.append((strings[name] if name < len(strings) else name, attrs))
        pos += csize
    return out, strings


def main(apk, member="AndroidManifest.xml"):
    z = zipfile.ZipFile(apk)
    els, strings = parse_axml(z.read(member))
    for name, attrs in els:
        if name not in INTERESTING:
            continue
        parts = []
        for an, atype, adata in attrs:
            if an not in ATTRS:
                continue
            if an in ATTR_RES:
                parts.append("%s=@0x%08x" % (an, adata))
            elif atype == 0x03:  # string
                parts.append("%s=%s" % (an, strings[adata]))
            elif atype == 0x12:  # boolean
                parts.append("%s=%s" % (an, "true" if adata == 0xFFFFFFFF else "false"))
            else:
                parts.append("%s=%d" % (an, adata))
        if parts:
            print(name, "|", ", ".join(parts))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "delivery/mobile/kate2-mobile.apk",
         sys.argv[2] if len(sys.argv) > 2 else "AndroidManifest.xml")
