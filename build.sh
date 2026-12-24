#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
latchet/bindings/kotlin/build.sh --android-packet "$PWD/app"
gradle --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleRelease "$@"
