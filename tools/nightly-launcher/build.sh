#!/usr/bin/env bash
# Usage: tools/nightly-launcher/build.sh
# Builds $SEGNO_WORK_ROOT/tools/SegnoNightly.app (ad-hoc signed, bundle id io.github.segno_app.nightly-launcher) from main.c.
# Rebuilding changes the ad-hoc signature, so the owner must grant Full Disk Access again afterwards: rebuild only when needed.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
source "$here/../../scripts/lib/env.sh" > /dev/null
script="$here/../../scripts/nightly-suite.sh"
script=$(cd "$(dirname "$script")" && pwd)/$(basename "$script")
app="$SEGNO_WORK_ROOT/tools/SegnoNightly.app"
rm -rf "$app"; mkdir -p "$app/Contents/MacOS"
clang -O2 -Wall -Werror -DNIGHTLY_SCRIPT="\"$script\"" -o "$app/Contents/MacOS/SegnoNightly" "$here/main.c"
cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>io.github.segno_app.nightly-launcher</string>
  <key>CFBundleName</key><string>SegnoNightly</string>
  <key>CFBundleExecutable</key><string>SegnoNightly</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSUIElement</key><true/>
</dict></plist>
PLIST
codesign --force --sign - --identifier io.github.segno_app.nightly-launcher "$app"
echo "built $app"
