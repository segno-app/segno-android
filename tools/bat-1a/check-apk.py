#!/usr/bin/env python3
"""BAT-1a: check whether an APK carries the battery diagnostics (dex strings and the export provider).

  python3 -I tools/bat-1a/check-apk.py <apk> absent    # a release build: nothing may remain
  python3 -I tools/bat-1a/check-apk.py <apk> present   # a preview (-pre) or debug build: the log must be there
Exit 0 when the expectation holds. Prints only marker names and counts, never APK contents.
"""
import sys
import zipfile

# Strings that only the diagnostics source set (app/src/batteryLog) or its manifest contribute.
MARKERS = [b'SegnoBatteryLog', b'battery-log', b'Export battery log', b'segno-battery-', b'position_tick',
           b'BatteryLogProvider', b'.batterylog', b'BatteryLog', b'BatteryIds', b'POSITION_TICK', b'http_bytes_in']


def scan(apk):
    found = {}
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if not (name.endswith('.dex') or name == 'AndroidManifest.xml'):
                continue
            data = z.read(name)
            # The binary manifest stores strings as UTF-16LE.
            for marker in MARKERS:
                n = data.count(marker) + (data.count(marker.decode().encode('utf-16-le')) if name.endswith('.xml') else 0)
                if n:
                    found[marker.decode()] = found.get(marker.decode(), 0) + n
    return found


def main():
    if len(sys.argv) != 3 or sys.argv[2] not in ('absent', 'present'):
        print(__doc__)
        return 2
    found = scan(sys.argv[1])
    print('markers found:', ', '.join(f'{k} x{v}' for k, v in sorted(found.items())) or 'none')
    if sys.argv[2] == 'absent':
        ok = not found
    else:
        ok = all(m in found for m in ('SegnoBatteryLog', 'Export battery log', 'position_tick', '.batterylog'))
    print('OK' if ok else 'FAILED', f'(expected {sys.argv[2]})')
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
