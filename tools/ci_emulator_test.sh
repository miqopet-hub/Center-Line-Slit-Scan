#!/usr/bin/env bash
# Runs the instrumentation tests on the emulator. On failure, prints test failures and relevant
# logcat lines as GitHub annotations.
set +e
./gradlew connectedDebugAndroidTest --no-daemon 2>&1 | tee emu.log
rc=${PIPESTATUS[0]}
if [ $rc -ne 0 ]; then
  grep -E "^e: |What went wrong|Execution failed|FAILED|AssertionError|Exception" emu.log | head -10 | while IFS= read -r l; do
    echo "::error::${l:0:480}"
  done
  adb logcat -d -t 800 2>/dev/null | grep -E "slitscan|AndroidRuntime|FATAL|CCodec|MediaCodec" | tail -12 | while IFS= read -r l; do
    echo "::error::logcat: ${l:0:440}"
  done
fi
if [ $rc -ne 0 ]; then
  w=$(grep -A10 "What went wrong" emu.log | tr '\n' ' ' | tr -s ' ')
  echo "::error::${w:0:900}"
fi
exit $rc
