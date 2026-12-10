#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the app from this tree's Java, resources, ikernel and display library, and takes every
# other part (the GPU library and host, Turnip, the Metal bundle, fwprep, the guest daemons and
# drivers) from an APK the CI built: for a machine without Rust, Go or the room for Mesa.
#   scripts/repack-apk.sh CI.apk [OUT.apk]
# ponytail: the CI APK's natives must come from a tree whose GPU/guest parts match this one.
set -e
cd "$(dirname "$0")/.."
CI="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
OUT="${2:-build/iDroid-xiaomi13.apk}"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
JAR="$SDK/platforms/android-36/android.jar"
NDK="${ANDROID_NDK:-$SDK/ndk/$(ls "$SDK/ndk" | sort -V | tail -1)}"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
KS=build/xiaomi13.keystore
O=build/repack
ANDROID_NDK="$NDK" scripts/build.sh
VC="$("$BT/aapt2" dump badging "$CI" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p")"
VN="$(git describe --tags --match 'v[0-9]*' --dirty | sed 's/^v//')-xiaomi13"
rm -rf "$O" && mkdir -p "$O/classes" "$O/dex" "$O/gen" "$O/x"
"$BT/aapt2" compile --dir app/res -o "$O/res.zip"
"$BT/aapt2" link --debug-mode -o "$O/base.apk" -I "$JAR" --manifest app/AndroidManifest.xml --java "$O/gen" \
  --version-code "$((VC + 1000))" --version-name "$VN" "$O/res.zip"
javac --release 8 -Xlint:-options -nowarn -cp "$JAR" -d "$O/classes" $(find app/src "$O/gen" -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 26 --output "$O/dex" $(find "$O/classes" -name '*.class')
(cd "$O/dex" && zip -q -j ../base.apk classes.dex)
(cd "$O/x" && unzip -q "$CI" 'lib/*' 'assets/*')
cp build/android/ikernel "$O/x/lib/arm64-v8a/libikernel.so"
# NDK r27's surface_control.h says `const ARect&` to C too: the pointer it is, in a copy before it.
H="$(dirname "$CC")/../sysroot/usr/include/android/surface_control.h"
mkdir -p "$O/inc/android" && sed 's/const ARect& \([a-z]*\)/const ARect* _Nonnull \1/g' "$H" > "$O/inc/android/surface_control.h"
"$CC" -I"$O/inc" -O2 -Wall -Wextra -shared -fPIC -o "$O/x/lib/arm64-v8a/libidroidpanel.so" app/jni/display.c \
  -landroid -lnativewindow -llog -ldl
"$CC" -O2 -Wall -Wextra -fPIE -pie -o "$O/x/lib/arm64-v8a/libidroidrelay.so" tools/display-relay.c
cp LICENSE "$O/x/assets/LICENSE"
(cd "$O/x" && zip -q -r ../base.apk lib assets)
"$BT/zipalign" -f 4 "$O/base.apk" "$O/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$OUT" "$O/aligned.apk"
ls -l "$OUT"
echo "repack-apk.sh: $VN ($((VC + 1000)))"
