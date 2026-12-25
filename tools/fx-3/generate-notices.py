#!/usr/bin/env python3
"""Refresh static runtime notices after :app:licenceInventory (no test dependencies)."""
from pathlib import Path
import io
import sys
import zipfile

root = Path(__file__).resolve().parents[2]
rows = (root / 'app/build/licences/runtime-artifacts.txt').read_text().splitlines()
texts = {}
coordinates = []
for row in rows:
    coordinate, filename = row.split('|', 1)
    if coordinate not in coordinates:
        coordinates.append(coordinate)
    def collect(z):
        for name in z.namelist():
            leaf = name.rsplit('/', 1)[-1].upper()
            if leaf.startswith(('LICENSE', 'LICENCE', 'NOTICE')) and not name.endswith('/'):
                text = z.read(name).decode('utf-8', errors='replace').strip()
                if text:
                    texts.setdefault(text, set()).add(coordinate)
    with zipfile.ZipFile(filename) as archive:
        collect(archive)
        if 'classes.jar' in archive.namelist():
            with zipfile.ZipFile(io.BytesIO(archive.read('classes.jar'))) as classes:
                collect(classes)
# AndroidX/Square/Kotlin artifacts are Apache-2.0. Their embedded notices include
# third-party terms (e.g. Kotlin's BSD/MIT portions). Fail if a new family needs review.
allowed = ('androidx.', 'org.jetbrains.', 'org.jetbrains:', 'com.squareup.', 'com.google.guava:',
           'com.google.errorprone:', 'com.google.code.findbugs:', 'org.jspecify:', 'org.checkerframework:')
assert all(c.startswith(allowed) for c in coordinates), 'Review licence of new dependency family'
apache = root / 'tools/fx-3/Apache-2.0.txt'
assert apache.exists()
sections = ['Bundled libraries\n\nRuntime dependency inventory (including transitive libraries):\n' + '\n'.join(coordinates),
            'AndroidX — Copyright The Android Open Source Project\nKotlin and kotlinx — Copyright JetBrains s.r.o. and contributors\nOkHttp and Okio — Copyright Square, Inc.\nGuava and Error Prone — Copyright Google LLC\nJSR-305 annotations — Copyright University of Maryland\nJSpecify — Copyright The JSpecify Authors\n\nThese libraries are licensed under Apache License 2.0, except the additional third-party terms reproduced below.',
            apache.read_text().strip()]
for supplemental in sorted((root / 'tools/fx-3/licences').glob('*.txt')):
    sections.append(supplemental.stem + '\n\n' + supplemental.read_text().strip())
sections.append((root / 'app/src/main/java/io/github/segno_app/android/playback/ogg/NOTICE.txt').read_text().strip())
for text, owners in sorted(texts.items(), key=lambda entry: sorted(entry[1])):
    sections.append('Notices from ' + ', '.join(sorted(owners)) + '\n\n' + text)
destination = root / 'app/src/main/assets/licenses/ThirdPartyNotices.txt'
content = '\n\n'.join(sections) + '\n'
if '--check' in sys.argv:
    assert destination.read_text() == content, 'Regenerate the bundled notices'
else:
    destination.write_text(content)
print(f'{len(coordinates)} runtime artifacts; {len(texts)} distinct embedded licence/notice texts')
