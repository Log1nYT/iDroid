#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the SMS bridge (guest/sms) on Linux, without a Mac or Apple's SDK, the way
# scripts/build-calls-linux.sh builds the calls' bridge. Output, laid out as the APK carries it:
#   build/guest-sms/assets/daemons/idroid-sms          (the notifications daemon, /usr/libexec)
#   build/guest-sms/assets/sms/DailySMS.app/           (the app, "SMS" on the Home Screen)
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-sms-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/sms
O=build/guest-sms
rm -rf "$O" && mkdir -p "$O/assets/daemons" "$O/assets/sms/DailySMS.app"
arm64e() {
  python3 - "$1" <<'PY'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<III", f.read(12)) != (0xFEEDFACF, 0x0100000C, 0):
        sys.exit("not the arm64 Mach-O ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
PY
}
build() {  # SOURCE OUTPUT
  "$CLANG" -target arm64-apple-ios16.0 -O2 -fno-objc-arc -fblocks -x objective-c -ffreestanding -nostdlibinc \
    -fno-stack-protector -Wno-objc-root-class -c "$1" -o "$2.o"
  "$LLD" -arch arm64 -platform_version ios 16.0 27.2 -fixup_chains -dead_strip -o "$2" "$2.o" "$S"/stubs/*.tbd
  rm -f "$2.o"
  arm64e "$2"
}
build "$S/idroid-sms.m" "$O/assets/daemons/idroid-sms"
"$LDID" -S"$S/entitlements.plist" -Idev.idroid.dailysms "$O/assets/daemons/idroid-sms"
build "$S/app.m" "$O/assets/sms/DailySMS.app/DailySMS"
cp "$S/Info.plist" "$S"/AppIcon60x60@*.png "$O/assets/sms/DailySMS.app/"
"$LDID" -S"$S/entitlements.plist" -Idev.idroid.dailysms "$O/assets/sms/DailySMS.app/DailySMS"
find "$O/assets" -type f | xargs ls -l
