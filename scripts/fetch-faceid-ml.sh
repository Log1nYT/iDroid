#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Fetches what the camera face check (app/src/.../FaceModel.java) runs on, pinned by sha256,
# into build/faceid-ml/:
#   jars/                  the TensorFlow Lite runtime's Java classes (Maven Central, Apache-2.0)
#   lib/arm64-v8a/         its native library
#   assets/faceid/         the face detector (RetinaFace) and recognizer (MobileFaceNet) from
#                          Qualcomm AI Hub's mobile_facenet release (Apache-2.0)
#   LICENSES.txt           their licenses, for the settings' license page
# Nothing here is Apple's. The build scripts take the directory when it is there.
set -e
cd "$(dirname "$0")/.."
O=build/faceid-ml
DL=build/faceid-ml-dl
TFL=2.16.1
MAVEN=https://repo1.maven.org/maven2/org/tensorflow
MFN=https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/mobile_facenet/releases/v0.68.0/mobile_facenet-tflite-float.zip

get() { # url file sha256
  if [ ! -f "$DL/$2" ] || ! echo "$3  $DL/$2" | sha256sum -c - >/dev/null 2>&1; then
    curl -fsSL -o "$DL/$2.part" "$1"
    echo "$3  $DL/$2.part" | sha256sum -c - >/dev/null || { echo "fetch-faceid-ml.sh: $2: checksum differs"; exit 1; }
    mv "$DL/$2.part" "$DL/$2"
  fi
}

mkdir -p "$DL"
get "$MAVEN/tensorflow-lite/$TFL/tensorflow-lite-$TFL.aar" tensorflow-lite.aar \
  34b065817e294e7dd3569504e8b9454938ceae453b6a459da54d5f6e45d3c94e
get "$MAVEN/tensorflow-lite-api/$TFL/tensorflow-lite-api-$TFL.aar" tensorflow-lite-api.aar \
  885b95bc9e47a4aa5cf8e71523aed9b05e397cfef1ea09773f13fea8b649fcee
get "$MFN" mobile_facenet.zip 110a1469df475c818a2b7f7744676f42160e0925367cb3b1a162460e37f2b0e7

rm -rf "$O" "$DL/x" && mkdir -p "$O/jars" "$O/lib/arm64-v8a" "$O/assets/faceid" "$DL/x"
for a in tensorflow-lite tensorflow-lite-api; do
  mkdir -p "$DL/x/$a" && (cd "$DL/x/$a" && unzip -q "../../$a.aar")
  cp "$DL/x/$a/classes.jar" "$O/jars/$a.jar"
done
cp "$DL/x/tensorflow-lite/jni/arm64-v8a/libtensorflowlite_jni.so" "$O/lib/arm64-v8a/"
(cd "$DL/x" && unzip -q ../mobile_facenet.zip)
cp "$DL"/x/mobile_facenet-tflite-float/face_detector.tflite "$DL"/x/mobile_facenet-tflite-float/face_recognizer.tflite "$O/assets/faceid/"
{
  echo "== TensorFlow Lite $TFL (org.tensorflow:tensorflow-lite, tensorflow-lite-api)"
  cat "$DL/x/tensorflow-lite/LICENSE"; echo
  echo "== MobileFaceNet face detector and recognizer (Qualcomm AI Hub mobile_facenet v0.68.0, from foamliu/MobileFaceNet)"
  echo "Licensed under the Apache License, Version 2.0 (above)."; echo
} > "$O/LICENSES.txt"
echo "fetch-faceid-ml.sh: $O ready"
