#!/bin/sh
# Runs the protocol and logbook tests in a container (no JDK or Gradle needed on the host).
# The repo root is mounted because the tests read ../../pwa/test/vectors.json.
set -eu
[ $# -gt 0 ] || set -- :protocol:test :logbook:test
root=$(cd "$(dirname "$0")/.." && pwd)
exec docker run --rm --user root \
  -v "$root":/work -v app-gradle-home:/gradle-home -e GRADLE_USER_HOME=/gradle-home \
  -w /work/android gradle:8-jdk21 gradle --no-daemon --console=plain "$@"
