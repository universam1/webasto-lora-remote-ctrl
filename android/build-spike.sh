#!/bin/sh
# Builds the spike APK in mingc/android-build-box (linux/amd64, Rosetta in Colima). The image has the Android SDK
# but no Gradle, so one is downloaded into the volume spike-gradle-home. spike-android-home keeps the debug
# signing key, so a new APK installs over the old one.
# Output: android/spike/build/spike-debug.apk
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
exec docker run --rm --platform linux/amd64 --user root \
  -v "$root":/work -v spike-gradle-home:/root/.gradle -v spike-android-home:/root/.android -e ANDROID_USER_HOME=/root/.android \
  -w /work/android mingc/android-build-box:latest bash -c '
set -eu
unset ANDROID_SDK_HOME
V=8.13
G=/root/.gradle/dist/gradle-$V/bin/gradle
if [ ! -x "$G" ]; then
  mkdir -p /root/.gradle/dist
  curl -fsSL "https://services.gradle.org/distributions/gradle-$V-bin.zip" -o /tmp/g.zip
  unzip -q /tmp/g.zip -d /root/.gradle/dist
fi
"$G" --no-daemon --console=plain -Dorg.gradle.jvmargs=-Xmx2g :spike:assembleDebug
cp spike/build/outputs/apk/debug/spike-debug.apk spike/build/spike-debug.apk
echo "APK: android/spike/build/spike-debug.apk"
'
