# Source from the repo root to use the same tool versions as CI.
tools="$PWD/.tools"
mkdir -p "$tools" || return 1
: > "$tools/env"
: > "$tools/path"
GITHUB_ENV="$tools/env" GITHUB_PATH="$tools/path" LATCHET_ACCEPT_ANDROID_LICENSES=yes \
    LATCHET_ANDROID_BUILD_ONLY=1 latchet/scripts/android-toolchain.sh "$tools" || return 1
while IFS= read -r entry; do export "$entry"; done < "$tools/env"
while IFS= read -r entry; do export PATH="$entry:$PATH"; done < "$tools/path"
unset tools entry
