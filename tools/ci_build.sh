#!/usr/bin/env bash
# Builds the debug APK. On failure, prints the compiler errors as GitHub annotations
# so they are visible without downloading logs.
set +e
./gradlew assembleDebug --no-daemon 2>&1 | tee build.log
rc=${PIPESTATUS[0]}
if [ $rc -ne 0 ]; then
  grep -E "^e: |error:|What went wrong|Execution failed|Could not" build.log | head -12 | while IFS= read -r l; do
    echo "::error::${l:0:480}"
  done
fi
exit $rc
