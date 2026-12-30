#!/usr/bin/env bash
set -euo pipefail
version=${GITHUB_REF_NAME#builds/android-}
adb install -g "CreatorCamera-$version.apk"
python3 tests/android/studio_layout.py android-layout
