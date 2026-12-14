#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the face set-up in iOS's Settings (guest/faceprefs) on Linux, without a Mac or Apple's
# SDK, as scripts/build-faceid-linux.sh builds SpringBoard's Face ID library. Output (the app
# copies assets/daemons/ to the root's /usr/libexec):
#   build/guest-faceprefs/assets/daemons/idroid-faceprefs.dylib
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-faceprefs-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/faceprefs
O=build/guest-faceprefs
rm -rf "$O" && mkdir -p "$O/assets/daemons"
out="$O/assets/daemons/idroid-faceprefs.dylib"
"$CLANG" -target arm64-apple-ios16.0 -O2 -fno-objc-arc -fblocks -x objective-c -ffreestanding -nostdlibinc \
  -fno-stack-protector -Wno-objc-root-class -c "$S/faceprefs.m" -o "$O/faceprefs.o"
"$LLD" -arch arm64 -platform_version ios 16.0 27.2 -dylib -fixup_chains -dead_strip \
  -install_name /usr/libexec/idroid-faceprefs.dylib -o "$out" "$O/faceprefs.o" "$S"/stubs/*.tbd
rm -f "$O/faceprefs.o"
python3 - "$out" <<'PY'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<IIII", f.read(16)) != (0xFEEDFACF, 0x0100000C, 0, 6):
        sys.exit("not the arm64 dylib ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
PY
"$LDID" -S "$out"
ls -l "$out"
