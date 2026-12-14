#!/bin/sh
# Builds the debug APK in the image mingc/android-build-box (linux/amd64, runs under Rosetta in Colima).
# The Mac needs no JDK or Android SDK. Output: app/build/outputs/apk/debug/app-debug.apk
set -e
cd "$(dirname "$0")"
GRADLE_VERSION=8.13
if [ ! -f gradlew ]; then
  docker run --rm --platform linux/amd64 -v "$PWD":/project -w /project mingc/android-build-box:latest bash -c \
    "curl -fsSL https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip -o /tmp/g.zip \
     && unzip -q /tmp/g.zip -d /opt && /opt/gradle-$GRADLE_VERSION/bin/gradle wrapper --gradle-version $GRADLE_VERSION --no-daemon"
fi
docker run --rm --platform linux/amd64 -v "$PWD":/project -v poc-gradle-home:/root/.gradle -v poc-android-home:/root/.android -w /project \
  mingc/android-build-box:latest ./gradlew --no-daemon assembleDebug
