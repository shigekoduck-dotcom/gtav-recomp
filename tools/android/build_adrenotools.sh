#!/bin/bash
# Fetch libadrenotools (BSD-2-Clause, https://github.com/bylaws/libadrenotools) into
# thirdparty/libadrenotools at a pinned commit. tools/android/build_game.sh then builds it into
# libgtav_fast.so / libmain.so (GTAV_ADRENOTOOLS_DIR) and tools/android/build_apk.sh packs its hook
# libraries, so the app can run custom GPU drivers (Mesa Turnip and other AdrenoTools packages)
# chosen in the app's "GPU driver" setting. Usage: tools/android/build_adrenotools.sh
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DIR=$ROOT/thirdparty/libadrenotools
COMMIT=8fae8ce254dfc1344527e05301e43f37dea2df80
if [ ! -d "$DIR/.git" ]; then
  git clone https://github.com/bylaws/libadrenotools "$DIR"
fi
git -C "$DIR" fetch --quiet origin
git -C "$DIR" checkout --quiet "$COMMIT"
git -C "$DIR" submodule update --init --recursive
echo "libadrenotools $(git -C "$DIR" rev-parse --short HEAD) in $DIR"
echo "Now: tools/android/build_game.sh (it picks it up), then tools/android/build_apk.sh"
