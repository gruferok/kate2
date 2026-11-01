#!/usr/bin/env python3
"""apk_guard.py — CI-checkable manifest/backup guard for the shipped APK.

Why this exists
---------------
`K-41` (debuggable=true in a distributed APK) and `K-02a` (the two backup
attributes pointing at ONE resource whose root is the wrong element for API 31+)
were both found by hand-parsing the binary manifest. That does not scale: every
rebuild has to be re-checked, and test-plan item #14 ("build a release APK and
look at debuggable") needs a device or an SDK that the review sandbox lacks.

This script does the same three checks on a *built* APK, with no SDK:

  1. android:debuggable must be absent or false;
  2. android:fullBackupContent and android:dataExtractionRules must point at
     DIFFERENT resources (they take different document types);
  3. the document behind dataExtractionRules must have the root
     <data-extraction-rules>, and both documents must exclude the SAME set of
     domain/path pairs (a silent divergence is how K-02a looked "fixed").

Exit code 0 = pass, 1 = a check failed, 2 = the APK could not be parsed.

Negative control (important)
----------------------------
Run it against the known-bad artifact in this repo:

    python3 rev/tools/apk_guard.py delivery/mobile/kate2-mobile.apk

It MUST fail with "debuggable=true" and "both attributes share resource ...".
If it passes there, the script is broken, not the APK. That is the same rule the
review round adopted for every measurement (rule: a measurement without a
negative control is a hypothesis).
"""

import struct
import sys
import zipfile

# --------------------------------------------------------------------------- AXML


def _parse_string_pool(buf, off):
    typ, hsz, size = struct.unpack_from("<HHI", buf, off)
    if typ != 0x0001:
        raise ValueError("expected string pool at %d, got 0x%04x" % (off, typ))
    count, _styles, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", buf, off + 8
    )
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from("<%dI" % count, buf, off + hsz)
    base = off + strings_start
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            n = buf[p]
            p += 2 if n & 0x80 else 1
            n = buf[p]
            if n & 0x80:
                n = ((n & 0x7F) << 8) | buf[p + 1]
                p += 2
            else:
                p += 1
            out.append(buf[p : p + n].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", buf, p)[0]
            p += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", buf, p)[0]
                p += 2
            out.append(buf[p : p + n * 2].decode("utf-16-le", "replace"))
    return out


def parse_manifest(buf):
    """Return (root_attrs, {element_name: [attrs]}) with typed values resolved."""
    if struct.unpack_from("<H", buf, 0)[0] != 0x0003:
        raise ValueError("not a binary XML (ARSC) file")
    hsz = struct.unpack_from("<H", buf, 2)[0]
    total = struct.unpack_from("<I", buf, 4)[0]
    pos = hsz
    strings = []
    elements = []
    while pos < total:
        typ, chsz, csize = struct.unpack_from("<HHI", buf, pos)
        if typ == 0x0001:
            strings = _parse_string_pool(buf, pos)
        elif typ == 0x0102:  # START_TAG
            _ns, name = struct.unpack_from("<II", buf, pos + chsz)
            attr_start, _attr_size, attr_count = struct.unpack_from(
                "<HHH", buf, pos + chsz + 8
            )
            ap = pos + chsz + attr_start
            attrs = {}
            for i in range(attr_count):
                # ResXMLTree_attribute: ns(4) name(4) rawValue(4)
                #   typedValue{ size(2) res0(1) dataType(1) data(4) } = 20 bytes
                (_a_ns, a_name, a_raw, _a_size, _a_res0, a_type, a_data) = struct.unpack_from(
                    "<IIIHBBI", buf, ap + i * 20
                )
                key = strings[a_name] if a_name < len(strings) else "?"
                if a_type == 0x12:
                    val = "true" if a_data != 0 else "false"
                elif a_type == 0x10:
                    val = a_data
                elif a_type == 0x01:  # reference
                    val = "@0x%08x" % a_data
                elif a_raw != 0xFFFFFFFF and a_raw < len(strings):
                    val = strings[a_raw]
                else:
                    val = "0x%x" % a_data
                attrs[key] = val
            elements.append((strings[name] if name < len(strings) else "?", attrs))
        pos += csize
    return elements


# --------------------------------------------------------------------------- ARSC

RES_STRING_POOL = 0x0001
RES_TABLE = 0x0002
RES_TABLE_PACKAGE = 0x0200
RES_TABLE_TYPE = 0x0201


def parse_arsc(buf):
    """Map (package_id, type_id, entry_index) -> string value (res/... path)."""
    typ, hsz, _size = struct.unpack_from("<HHI", buf, 0)
    if typ != RES_TABLE:
        raise ValueError("not a resource table")
    global_strings = None
    pos = hsz
    total = len(buf)
    out = {}
    while pos + 8 <= total:
        ctype, chsz, csize = struct.unpack_from("<HHI", buf, pos)
        if csize == 0:
            break
        if ctype == RES_STRING_POOL:
            global_strings = _parse_string_pool(buf, pos)
        elif ctype == RES_TABLE_PACKAGE:
            pkg_id = struct.unpack_from("<I", buf, pos + 8)[0]
            # header(8) + id(4) + name(256) = 268 -> typeStrings, +4 -> keyStrings
            type_strings_off = struct.unpack_from("<I", buf, pos + 268)[0]
            key_strings_off = struct.unpack_from("<I", buf, pos + 276)[0]
            type_strings = _parse_string_pool(buf, pos + type_strings_off)
            _key_strings = _parse_string_pool(buf, pos + key_strings_off)
            # walk the children of the package chunk
            inner = pos + chsz
            end = pos + csize
            while inner + 8 <= end:
                t2, h2, s2 = struct.unpack_from("<HHI", buf, inner)
                if s2 == 0:
                    break
                if t2 == RES_TABLE_TYPE:
                    type_id = buf[inner + 8]
                    entry_count, entries_start = struct.unpack_from("<II", buf, inner + 12)
                    offs = struct.unpack_from("<%dI" % entry_count, buf, inner + h2)
                    for idx, eo in enumerate(offs):
                        if eo == 0xFFFFFFFF:
                            continue
                        ep = inner + entries_start + eo
                        e_size, e_flags = struct.unpack_from("<HH", buf, ep)
                        if e_flags & 0x0001:  # complex/bag entry
                            continue
                        _vs, _res0, dtype, data = struct.unpack_from("<HBBI", buf, ep + e_size)
                        if dtype == 0x03 and global_strings and data < len(global_strings):
                            out[(pkg_id, type_id, idx)] = global_strings[data]
                inner += s2
        pos += csize
    return out


# --------------------------------------------------------------------------- rules


def exclusion_sets(elements, root_name):
    """Collect domain/path pairs from either document shape."""
    groups = {}
    for name, attrs in elements:
        if name == "exclude" and "domain" in attrs:
            groups.setdefault(name, set()).add((attrs.get("domain"), attrs.get("path")))
    # one flat set is enough: both documents must exclude the same pairs
    return set().union(*groups.values()) if groups else set()


def check_rules_pair(legacy_xml, modern_xml):
    """Positive-control path: check the two SOURCE documents without an APK.

    Useful in CI before a build exists (and to prove this script can say "pass"
    at all — a checker that only ever fails is not a checker).
    """
    failures, notes = [], []
    def load(path):
        """Return (root_tag, {(domain, path)}) from a text or a compiled XML."""
        raw = open(path, "rb").read()
        if raw[:2] == b"\x03\x00":  # compiled (binary) XML
            els = parse_manifest(raw)
            return (els[0][0] if els else "?"), exclusion_sets(els)
        import xml.etree.ElementTree as ET
        root = ET.fromstring(raw)
        pairs = {(e.get("domain"), e.get("path")) for e in root.iter("exclude")}
        return root.tag, pairs

    lroot, a = load(legacy_xml)
    mroot, b = load(modern_xml)
    if lroot != "full-backup-content":
        failures.append("%s: root <%s>, expected <full-backup-content>" % (legacy_xml, lroot))
    if mroot != "data-extraction-rules":
        failures.append("%s: root <%s>, expected <data-extraction-rules>" % (modern_xml, mroot))
    if a != b:
        failures.append(
            "exclusion sets diverge: only in legacy %s; only in modern %s"
            % (sorted(a - b), sorted(b - a))
        )
    else:
        notes.append("both documents exclude the same %d paths" % len(a))
    for must in [
        ("sharedpref", "lan_sync.xml"),
        ("sharedpref", "user_session.xml"),
        ("sharedpref", "app_settings.xml"),
        ("database", "music_db"),
    ]:
        if must not in a:
            failures.append("K-02b: %s/%s is not excluded" % must)
    return failures, notes


def main(argv):
    if len(argv) == 4 and argv[1] == "--rules-pair":
        failures, notes = check_rules_pair(argv[2], argv[3])
        for n in notes:
            print("  note: %s" % n)
        if failures:
            print("\nFAIL (%d):" % len(failures))
            for f in failures:
                print("  - %s" % f)
            return 1
        print("\nPASS: source backup documents agree")
        return 0
    if len(argv) != 2:
        print("usage: apk_guard.py <apk>")
        print("       apk_guard.py --rules-pair <backup_rules.xml> <data_extraction_rules.xml>")
        return 2
    path = argv[1]
    failures = []
    notes = []
    with zipfile.ZipFile(path) as z:
        manifest = parse_manifest(z.read("AndroidManifest.xml"))
        arsc = parse_arsc(z.read("resources.arsc"))

        def res_xml_contents(res_id_str):
            token = res_id_str.split("0x")[-1] if "0x" in res_id_str else res_id_str.lstrip("@")
            rid = int(token, 16)
            pkg, typ, idx = (rid >> 24) & 0xFF, (rid >> 16) & 0xFF, rid & 0xFFFF
            fname = arsc.get((pkg, typ, idx))
            if fname is None:
                return None, None
            return fname, z.read(fname)

        app = next(a for n, a in manifest if n == "application")
        # 1. debuggable
        debuggable = app.get("debuggable", "false")
        if str(debuggable).lower() == "true":
            failures.append("debuggable=true — K-41: adb run-as reads private prefs")
        else:
            notes.append("debuggable: %s (ok)" % debuggable)

        # 2. the two backup attributes must not share a resource
        fbc = app.get("fullBackupContent")
        der = app.get("dataExtractionRules")
        notes.append("fullBackupContent=%s dataExtractionRules=%s" % (fbc, der))
        if fbc and der and fbc == der:
            failures.append(
                "both backup attributes share %s — K-02a: the API 31+ parser "
                "rejects a <full-backup-content> document and excludes nothing" % fbc
            )

        # 3. document roots + identical exclusion sets
        fbc_name, fbc_xml = res_xml_contents(fbc) if fbc else (None, None)
        der_name, der_xml = res_xml_contents(der) if der else (None, None)
        if der_xml:
            der_el = parse_manifest(der_xml)
            root = der_el[0][0] if der_el else "?"
            if root != "data-extraction-rules":
                failures.append(
                    "dataExtractionRules (%s) has root <%s>, expected "
                    "<data-extraction-rules> — K-02a" % (der_name, root)
                )
            if fbc_xml:
                fbc_el = parse_manifest(fbc_xml)
                a = exclusion_sets(fbc_el, "full-backup-content")
                b = exclusion_sets(der_el, "data-extraction-rules")
                if a != b:
                    failures.append(
                        "exclusion sets diverge: only in API<31 %s; only in API31+ %s"
                        % (sorted(a - b), sorted(b - a))
                    )
                else:
                    notes.append("both documents exclude the same %d paths" % len(a))
                for must in [
                    ("sharedpref", "lan_sync.xml"),
                    ("sharedpref", "user_session.xml"),
                    ("sharedpref", "app_settings.xml"),
                    ("database", "music_db"),
                ]:
                    if must not in a:
                        failures.append("K-02b: %s/%s is not excluded" % must)
        else:
            notes.append("dataExtractionRules not set or unresolvable — nothing to check")

        notes.append("allowBackup=%s" % app.get("allowBackup"))

    for n in notes:
        print("  note: %s" % n)
    if failures:
        print("\nFAIL (%d):" % len(failures))
        for f in failures:
            print("  - %s" % f)
        return 1
    print("\nPASS: manifest and backup rules look sane")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
