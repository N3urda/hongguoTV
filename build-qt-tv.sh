#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
root="$PWD"
: "${ANDROID_HOME:?Set Android SDK path}" "${QT_ROOT:?Set Qt 6.12.0 path}" "${QT_SSL:?Set Qt Android OpenSSL arm64 directory}"
: "${JAVA_HOME:?Set JDK 21 path}" "${JAVA17_HOME:?Set JDK 17 path}"
(
 cd kotlin-tv
 JAVA_HOME="$JAVA17_HOME" ./gradlew :core:test :qt-bridge:test :qt-bridge:qtJars
)
cd qt-tv
python3 experiments/qt-quick/build.py --qt "$QT_ROOT" --openssl "$QT_SSL" \
  --n3-jars "$root/kotlin-tv/qt-bridge/build/qt-jars" \
  --output "$root/work/tv"
