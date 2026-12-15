#!/bin/sh
# Builds the app APK and runs its unit tests in mingc/android-build-box (linux/amd64, Rosetta in Colima). Same volumes
# as build-spike.sh: the Gradle download and the debug signing key are shared, so a new APK installs over the old one.
# AndroidX needs android.useAndroidX; there is no gradle.properties, so it goes in on the command line.
# The version comes from the git tag like FW_VERSION (git describe, "v" removed).
# Output: android/app/build/app-debug.apk
# Optional arguments replace the Gradle tasks, e.g. ":app:assembleRelease" (unsigned without ANDROID_KEYSTORE_FILE, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS and ANDROID_KEY_PASSWORD; the file path is the one inside the container, below /work).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
ver=$(git -C "$root" describe --tags --match 'v[0-9]*' --dirty 2>/dev/null | sed 's/^v//' || true)
exec docker run --rm --platform linux/amd64 --user root \
  -v "$root":/work -v spike-gradle-home:/root/.gradle -v spike-android-home:/root/.android -e ANDROID_USER_HOME=/root/.android -e ANDROID_KEYSTORE_FILE -e ANDROID_KEYSTORE_PASSWORD -e ANDROID_KEY_ALIAS -e ANDROID_KEY_PASSWORD -e APP_VERSION="${ver:-0.0.0-dev}" -e TASKS="${*:-:app:testDebugUnitTest :app:assembleDebug}" \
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
"$G" --no-daemon --console=plain -Dorg.gradle.jvmargs=-Xmx3g -Pandroid.useAndroidX=true -PappVersion="$APP_VERSION" $TASKS
if [ -f app/build/outputs/apk/debug/app-debug.apk ]; then
  cp app/build/outputs/apk/debug/app-debug.apk app/build/app-debug.apk
  echo "APK: android/app/build/app-debug.apk"
fi
ls app/build/outputs/apk/*/*.apk
'
