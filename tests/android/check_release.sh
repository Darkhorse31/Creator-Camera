#!/usr/bin/env bash
set -euo pipefail
version=${GITHUB_REF_NAME#builds/android-}
adb install -g "CreatorCamera-$version.apk"
if ! python3 tests/android/studio_layout.py android-layout; then
  adb exec-out screencap -p > android-layout/failure.png || true
  adb logcat -d -s AndroidRuntime > android-layout/crash.log || true
  cat android-layout/crash.log
  adb shell cat /sdcard/studio.xml > android-layout/last-hierarchy.xml || true
  adb shell dumpsys activity activities | rg "mResumedActivity|topResumedActivity" || true
  exit 1
fi
