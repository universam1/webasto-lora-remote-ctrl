#!/bin/sh
# One-off: creates the release keystore of the app and stores it as the four GitHub secrets that the job "android" of
# .github/workflows/release.yml reads. Run it once, from a machine where `gh` is logged in to the repository.
# Usage: android/release-key.sh <directory outside the repository>
# The directory then holds release.jks and secrets.txt. Keep both safe: a lost key means installed apps cannot be updated.
set -eu
out=${1:?directory for release.jks and secrets.txt}
[ ! -e "$out/release.jks" ] || { echo "$out/release.jks exists" >&2; exit 1; }
mkdir -p "$out"
out=$(cd "$out" && pwd)
pass=$(openssl rand -hex 16)
docker run --rm --platform linux/amd64 --user root -v "$out":/out mingc/android-build-box:latest \
  keytool -genkeypair -keystore /out/release.jks -storepass "$pass" -keypass "$pass" -alias webasto-app \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Webasto app"
printf 'alias: webasto-app\nstore and key password: %s\n' "$pass" > "$out/secrets.txt"
chmod 600 "$out/secrets.txt" "$out/release.jks"
base64 < "$out/release.jks" | tr -d '\n' | gh secret set ANDROID_KEYSTORE_B64
printf '%s' "$pass" | gh secret set ANDROID_KEYSTORE_PASSWORD
printf '%s' "$pass" | gh secret set ANDROID_KEY_PASSWORD
printf '%s' webasto-app | gh secret set ANDROID_KEY_ALIAS
echo "Secrets set. Back up $out."
