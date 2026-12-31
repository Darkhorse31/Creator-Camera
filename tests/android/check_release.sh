#!/usr/bin/env bash
set -euo pipefail
version=${GITHUB_REF_NAME#builds/}
version=${version#android-}
if [[ "$version" == *-test ]]; then export MONITOR_TEST=1; fi
mkdir -p android-layout
adb install -g "CreatorCamera-$version.apk"
adb logcat -c
if ! python3 tests/android/studio_layout.py android-layout; then
  adb exec-out screencap -p > android-layout/failure.png || true
  adb logcat -d > android-layout/logcat.txt || true
  adb shell cat /sdcard/studio.xml > android-layout/last-hierarchy.xml || true
  adb shell dumpsys activity activities > android-layout/activities.txt || true
  adb shell dumpsys window windows > android-layout/windows.txt || true
  grep -E 'mResumedActivity|topResumedActivity' android-layout/activities.txt || true
  exit 1
fi
