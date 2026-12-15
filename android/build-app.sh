#!/bin/sh
# Builds the app APK and runs its unit tests in mingc/android-build-box (linux/amd64, Rosetta in Colima). Same volumes
# as build-spike.sh: the Gradle download and the debug signing key are shared, so a new APK installs over the old one.
# AndroidX needs android.useAndroidX; there is no gradle.properties, so it goes in on the command line.
# Output: android/app/build/app-debug.apk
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
"$G" --no-daemon --console=plain -Dorg.gradle.jvmargs=-Xmx3g -Pandroid.useAndroidX=true :app:testDebugUnitTest :app:assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk app/build/app-debug.apk
echo "APK: android/app/build/app-debug.apk"
'
